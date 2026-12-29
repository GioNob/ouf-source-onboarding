package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector;
import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/** Same picker, without requiring a second upload or a configured upload adapter. */
@RestController
@RequestMapping("/trusted-human/managed-files")
@ConditionalOnProperty(name="ouf.authorization.ths.enabled",havingValue="true")
public class ManagedCsvHeaderPage {
  private final ManagedFileService files;
  private final TrustedActorResolver actors;
  private final ManagedFileContentInspector inspector;
  private final ObjectMapper json;

  ManagedCsvHeaderPage(ManagedFileService files,TrustedActorResolver actors,ManagedFileContentInspector inspector,ObjectMapper json) {
    this.files=files;
    this.actors=actors;
    this.inspector=inspector;
    this.json=json;
  }

  private PrincipalContext owner(HttpServletRequest request) {
    var principal=SourceApiThs.principal(request);
    actors.requireHuman(request,"ouf.managed-source.file.upload");
    actors.requireHuman(request,"ouf.managed-source.preview");
    return principal;
  }

  @GetMapping(path="/",params="profileId")
  ResponseEntity<byte[]> page(HttpServletRequest request) throws IOException {
    owner(request);
    return ManagedFilePickerPage.asset("managed-file-picker.html",MediaType.TEXT_HTML,inspector,json);
  }

  @GetMapping("/picker.js")
  ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    SourceApiThs.principal(request);
    actors.requireHuman(request,"ouf.managed-source.file.upload");
    return ManagedFilePickerPage.asset("managed-file-picker.js",MediaType.valueOf("text/javascript"),inspector,json);
  }

  @GetMapping(path="/session",params="isolations")
  public ResponseEntity<?> isolations(@RequestParam(required=false) UUID assetId,
      @RequestParam(required=false) UUID handoff,@RequestParam(required=false) UUID pinned,
      @RequestParam int offset,HttpServletRequest request) {
    var p=owner(request);
    if((assetId==null)==(handoff==null)) throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST);
    var asset=assetId==null?files.stagedAsset(handoff,p.tenantId(),p.subjectId()):assetId;
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(files.isolations(asset,pinned,offset,p.tenantId(),p.subjectId()));
  }

  @GetMapping(path="/session",params={"profileId","!isolations"})
  public ResponseEntity<?> header(@RequestParam UUID assetId,@RequestParam UUID profileId,HttpServletRequest request) {
    var person=owner(request);
    var csrf=SourceApiThs.csrf(request);
    var header=files.csvHeader(assetId,profileId,person.tenantId(),person.subjectId());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
        Map.of("header",header,"csrfToken",csrf.getToken(),"csrfHeader",csrf.getHeaderName()));
  }

  @PostMapping(path="/upload",params={"profileId","!preview"})
  public ResponseEntity<?> confirm(@RequestParam UUID assetId,@RequestParam UUID profileId,
      @RequestHeader("X-Confirmed-CSV") String fingerprint,HttpServletRequest request) {
    var person=owner(request);
    files.confirmCsvHeader(assetId,profileId,person.tenantId(),person.subjectId(),fingerprint);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("confirmed",true));
  }
}
