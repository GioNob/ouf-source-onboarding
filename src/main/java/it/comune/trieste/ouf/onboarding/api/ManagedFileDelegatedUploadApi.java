package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
import it.comune.trieste.ouf.onboarding.application.SpatialTables;
import it.comune.trieste.ouf.onboarding.application.ManagedFileStagingStore;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Internal streaming owner endpoint; only a Gateway-signed HUMAN delegation can enter. */
@RestController
@ConditionalOnBean(ManagedFileStagingStore.class)
public class ManagedFileDelegatedUploadApi {
  private final PermissionDelegationVerifier receipts;
  private final ManagedFileService files;
  private final ManagedFileStagingStore storage;
  private final ManagedFileContentInspector inspector;
  public ManagedFileDelegatedUploadApi(PermissionDelegationVerifier receipts,ManagedFileService files,ManagedFileStagingStore storage,ManagedFileContentInspector inspector){
    this.inspector=inspector;this.receipts=receipts;this.files=files;this.storage=storage;
  }
  // The fallback lets the owner return its governed 415 for a disabled or unknown format.
  @PostMapping(path="/api/internal/v1/onboarding/managed-file-mcp/upload", consumes={ManagedFileContentInspector.CSV,
      ManagedFileContentInspector.XLSX, ManagedFileContentInspector.GPKG, ManagedFileContentInspector.ZIP, "*/*"})
  public ResponseEntity<Map<String,Object>> upload(HttpServletRequest request) throws IOException {
    var delegated=receipts.verifyManagedUpload(request.getHeader("X-OUF-Managed-File-Receipt"),request.getRequestURI(),request.getContentType());
    var format=inspector.requireFormat(delegated.mediaType());
    inspector.checkSize(format,delegated.expectedLength());
    if(request.getContentLengthLong()!=delegated.expectedLength())
      throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_FILE_SIZE_MISMATCH","Declared upload size differs from signed size");
    Path spool=Files.createTempFile("ouf-delegated-intake-",".upload");
    try (var spatial=format.spatial()?SpatialTables.reserve():null) {
      var digest=MessageDigest.getInstance("SHA-256");long size=0;
      try(var input=request.getInputStream();var output=Files.newOutputStream(spool)){
        byte[] chunk=new byte[64*1024];
        for(int n;(n=input.read(chunk))!=-1;){
          size+=n;
          if(size>delegated.expectedLength())throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_FILE_SIZE_MISMATCH","Upload exceeds signed size");
          digest.update(chunk,0,n);output.write(chunk,0,n);
        }
      }
      if(size!=delegated.expectedLength())throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_FILE_SIZE_MISMATCH","Upload is incomplete");
      if(!delegated.expectedHash().equals("sha256:"+HexFormat.of().formatHex(digest.digest())))
        throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_FILE_HASH_MISMATCH","Upload checksum mismatch");
      final long checkedSize=size;
      var principal=delegated.principal();
      Map<String,Object> asset;
      if(format.spatial()){
        var output=inspector.requireFormat(ManagedFileContentInspector.GPKG);
        byte[] original=Files.readAllBytes(spool);
        var table=spatial.read(original,format.extension());
        byte[] derived=table.bytes();
        inspector.verify(output,derived);
        String[] written={null};
        try {
          asset=files.registerDelegatedSpatial(principal.tenantId(),principal.subjectId(),delegated.fileId(),
              delegated.idempotencyKey(),original,table,()->{
                try {
                  return written[0]=storage.put(new java.io.ByteArrayInputStream(derived),derived.length,output.mediaType());
                } catch(IOException e){
                  throw new DomainFailure(HttpStatus.BAD_GATEWAY,"ONB_STAGING_WRITE_FAILED","Managed file staging write failed");
                }
              });
        } catch(RuntimeException failure){
          if(written[0]==null) throw failure;
          var committed=files.reconcileSpatial(written[0],table.origin(),principal.subjectId(),principal.tenantId());
          if(committed.isEmpty()){
            storage.discard(written[0]);
            throw failure;
          }
          asset=Map.of("assetId",committed.get().get("asset_id"),"status","STAGED");
        }
      } else asset=files.registerDelegatedUpload(principal.tenantId(),principal.subjectId(),delegated.fileId(),
          delegated.idempotencyKey(),delegated.expectedHash(),checkedSize,format.mediaType(),()->{
            try {
              inspector.verify(format,Files.readAllBytes(spool));
              try(var input=Files.newInputStream(spool)){return storage.put(input,checkedSize,format.mediaType());}
            }
            catch(IOException e){throw new DomainFailure(HttpStatus.BAD_GATEWAY,"ONB_STAGING_WRITE_FAILED","Managed file staging write failed");}
          });
      return ResponseEntity.status(HttpStatus.CREATED).body(
          it.comune.trieste.ouf.onboarding.application.ManagedMcpObservation.handoff(asset));
    }catch(NoSuchAlgorithmException e){throw new IllegalStateException("SHA-256 unavailable",e);}
    finally{Files.deleteIfExists(spool);}
  }
  @ExceptionHandler(SecurityException.class) ResponseEntity<?> denied(){
    return ResponseEntity.status(403).body(Map.of("code","ONB_MANAGED_FILE_RECEIPT_INVALID"));
  }
}
