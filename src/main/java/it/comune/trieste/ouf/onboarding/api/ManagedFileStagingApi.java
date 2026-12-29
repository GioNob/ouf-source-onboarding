package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.ManagedFileChatHandoff;
import it.comune.trieste.ouf.onboarding.application.ManagedFileChatHandoff.Upload;
import java.util.UUID;
import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
import it.comune.trieste.ouf.onboarding.application.SpatialTables;
import it.comune.trieste.ouf.onboarding.application.ExcelTables;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.onboarding.application.ManagedFileStagingStore;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnBean(ManagedFileStagingStore.class)
public class ManagedFileStagingApi {
  /** Declared by the person. X-OUF-* is reserved: the Gateway clears it from every browser request. */
  static final String FILE_NAME="X-File-Name";
  static final String CHOICE="X-Excel-Choice";
  static final String NAMES="X-Excel-Names";
  static final String RECEIPT="X-Upload-Receipt";
  @org.springframework.beans.factory.annotation.Autowired private ManagedFileChatHandoff handoffs;
  @org.springframework.beans.factory.annotation.Autowired private CsvBinding binding;
  @org.springframework.beans.factory.annotation.Autowired private it.comune.trieste.ouf.onboarding.application.CsvExecutionAccess access;
  private final ManagedFileContentInspector inspector;
  private final ManagedFileStagingStore storage;
  private final ManagedFileService files;
  private final TrustedActorResolver actors;
  public ManagedFileStagingApi(ManagedFileStagingStore storage,ManagedFileService files,ManagedFileContentInspector inspector,TrustedActorResolver actors){
    this.inspector=inspector;this.storage=storage;this.files=files;this.actors=actors;
  }

  @PostMapping(path="/api/managed-sources/v1/files")
  public ResponseEntity<Map<String,Object>> upload(HttpServletRequest request,
      @RequestHeader(value="X-Content-SHA256",required=false) String declaredHash) throws IOException {
    var actor=actors.requireHuman(request,"ouf.managed-source.file.upload");
    var principal=ServletAuthorization.principal(request).context();
    if(!actor.subject().equals(principal.subjectId()))throw new DomainFailure(HttpStatus.FORBIDDEN,"ONB_FILE_OWNER_DENIED","Authenticated upload owner differs");
    String encodedName=request.getHeader(FILE_NAME);
    String fileName=encodedName==null?null:java.net.URLDecoder.decode(encodedName,java.nio.charset.StandardCharsets.UTF_8);
    ManagedFileService.validateFileName(fileName);
    var format=inspector.uploadFormat(request.getContentType());
    inspector.checkSize(format,request.getContentLengthLong());
    Path staged=Files.createTempFile("ouf-managed-intake-",".upload");
    try (var reader=format.excel()?inspector.excel().reserve():null;
         var spatial=format.spatial()?SpatialTables.reserve():null) {
      MessageDigest digest=MessageDigest.getInstance("SHA-256");
      long size=0;
      try(var target=Files.newOutputStream(staged);InputStream source=request.getInputStream()) {
        byte[] chunk=new byte[64*1024];
        for(int n;(n=source.read(chunk))!=-1;){
          size+=n;
          inspector.checkSize(format,size);
          digest.update(chunk,0,n);
          target.write(chunk,0,n);
        }
      }
      if(size==0)throw new DomainFailure(HttpStatus.BAD_REQUEST,"ONB_FILE_SIZE_INVALID","File is empty");
      String hash="sha256:"+java.util.HexFormat.of().formatHex(digest.digest());
      if(declaredHash!=null&&!hash.equals(declaredHash))throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_FILE_HASH_MISMATCH","Upload checksum mismatch");
      Upload upload=null;
      String receipt=request.getHeader(RECEIPT);
      if(receipt!=null) {
        UUID id=UUID.fromString(receipt);
        if(!id.toString().equals(receipt) || declaredHash==null) throw new IllegalArgumentException("Invalid receipt");
        upload=handoffs.forwarded(id,principal.tenantId(),actor.subject(),hash,format.mediaType(),encodedName,
            request.getHeader(CHOICE),request.getHeader(NAMES));
        var existing=handoffs.registered(upload);
        if(existing!=null) return created(existing);
      }
      byte[] original=Files.readAllBytes(staged);
      if(format.excel()) {
        var choice=ExcelTables.Choice.parse(request.getHeader(CHOICE));
        var table=reader.confirm(original,format.extension(),choice,request.getHeader(NAMES));
        byte[] csv=table.csv();
        var csvFormat=inspector.requireFormat(ManagedFileContentInspector.CSV);
        inspector.verify(csvFormat,csv);
        String ref=storage.put(new java.io.ByteArrayInputStream(csv),csv.length,csvFormat.mediaType());
        Map<String,Object> asset;
        try {
          asset=register(upload,ref,hash,null,()->files.registerExcel(ref,original,table,actor.subject(),principal.tenantId(),fileName));
        } catch (RuntimeException failure) {
          // A lost commit reply is not a rollback. Wait for the registering transaction to finish
          // before trusting absence. If reconciliation fails, keep the object for intervention.
          boolean rolledBack=failure instanceof org.springframework.transaction.UnexpectedRollbackException
              || failure instanceof org.springframework.transaction.CannotCreateTransactionException;
          var committed=rolledBack
              ? java.util.Optional.<Map<String,Object>>empty()
              : files.reconcileExcel(ref,table.origin(),actor.subject(),principal.tenantId());
          if (committed.isEmpty()) {
            storage.discard(ref);
            throw failure;
          }
          asset=committed.get();
        }
        return created(asset);
      }
      if(request.getHeader(CHOICE)!=null || request.getHeader(NAMES)!=null)throw ExcelTables.Failure.WRONG_FORMAT.error();
      if(format.spatial()){
        var table=spatial.read(original,format.extension());
        byte[] bytes=table.bytes();
        var output=inspector.requireFormat(ManagedFileContentInspector.GPKG);
        inspector.verify(output,bytes);
        String ref=storage.put(new java.io.ByteArrayInputStream(bytes),bytes.length,output.mediaType());
        Map<String,Object> asset;
        try {
          asset=register(upload,ref,hash,null,()->files.registerSpatial(ref,original,table,actor.subject(),principal.tenantId(),fileName));
        } catch(RuntimeException failure){
          var committed=files.reconcileSpatial(ref,table.origin(),actor.subject(),principal.tenantId());
          if(committed.isEmpty()){
            storage.discard(ref);
            throw failure;
          }
          asset=committed.get();
        }
        var result=new java.util.LinkedHashMap<>(asset);
        var notes=table.origin().layers().stream().flatMap(layer->layer.warnings().stream()).distinct().toList();
        long count=table.origin().layers().stream().mapToLong(layer->layer.issues().size()).sum();
        if(count>0 || !notes.isEmpty()){
          result.put("spatialNotice",(count==0?"":"Anomalie: "+count+". ")+
              String.join(" ",notes.stream().limit(10).toList()));
        }
        return created(result);
      }
      inspector.verify(format,original);
      var header=upload!=null && ManagedFileContentInspector.CSV.equals(format.mediaType())?inspector.csvHeader(original):null;
      String ref;
      try(var source=Files.newInputStream(staged)){ref=storage.put(source,size,format.mediaType());}
      try {
        return created(register(upload,ref,hash,header,()->files.registerOwned(null,ref,hash,format.mediaType(),original.length,
            actor.subject(),"retention://managed-files/30d",principal.tenantId(),fileName)));
      } catch(RuntimeException failure) {
        var committed=files.reconcileUpload(ref,hash,format.mediaType(),actor.subject(),principal.tenantId());
        if(committed.isPresent()) return created(committed.get());
        storage.discard(ref);
        throw failure;
      }
    } catch(NoSuchAlgorithmException e){throw new IllegalStateException("SHA-256 unavailable",e);}
      finally {Files.deleteIfExists(staged);}
  }
  private Map<String,Object> register(Upload upload,String ref,String digest,java.util.List<String> header,
                                      java.util.function.Supplier<Map<String,Object>> create) {
    if(upload==null) return create.get();
    var asset=handoffs.register(upload,digest,header,create);
    // A concurrent registration won after the preflight. Each put has its own fresh reference.
    if(!ref.equals(asset.get("staging_ref"))) storage.discard(ref);
    return asset;
  }

  private static ResponseEntity<Map<String,Object>> created(Map<String,Object> asset) {
    return ResponseEntity.created(URI.create("/api/onboarding/v1/managed-files/"+asset.get("asset_id"))).body(asset);
  }

  @GetMapping(path="/api/internal/v1/onboarding/managed-files/content",produces="application/octet-stream")
  public ResponseEntity<byte[]> read(@RequestParam(value="ref",required=false) String ref,HttpServletRequest request){
    if(!CsvBinding.singleParameter(request,"ref",ref)) return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    try {
      return content(ref,request);
    } catch(SecurityException denied) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
  }

  private ResponseEntity<byte[]> content(String ref,HttpServletRequest request){
    byte[] content;
    if(request.getHeader(CsvBinding.HEADER)!=null || access.protectedFile(ref)) {
      try {
        binding.csv(request,"ouf.internal.object-storage.read");
        if(request.getHeader("Idempotency-Key")!=null) throw new SecurityException();
        var actor=ServletAuthorization.principal(request).context();
        var expected=access.file(actor,ref);
        content=storage.get(ref);
        var digest=MessageDigest.getInstance("SHA-256").digest(content);
        if(!expected.equals("sha256:"+java.util.HexFormat.of().formatHex(digest))
            || !expected.equals(access.file(actor,ref))) throw new SecurityException();
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
            .contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(content.length).body(content);
      } catch(IllegalArgumentException | NoSuchAlgorithmException denied) {
        if(denied.getCause()!=null) throw new CsvDatabaseResolver.Denied(null,denied);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
      }
    }
    actors.requireService(request,"ouf.object-storage.content.read");
    content=storage.get(ref);
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).contentLength(content.length).body(content);
  }
}

