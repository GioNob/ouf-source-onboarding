package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import it.comune.trieste.ouf.onboarding.authorization.*;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/internal/v1/authorization/permissions")
public class PermissionProposalApi {
 private final PermissionDelegationVerifier verifier;private final PermissionProposalService service;private final AuthorizationAdminService admin;private final ObjectReader requestJson;
 public PermissionProposalApi(PermissionDelegationVerifier verifier,PermissionProposalService service,AuthorizationAdminService admin,ObjectMapper json){
  this.verifier=verifier;this.service=service;this.admin=admin;
  this.requestJson=json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
 }
 public record Query(String subjectId,String externalRoleRef,Integer limit,String after,String policyRef,String view){}
 public record Status(UUID proposalId){}
 private <T>T body(byte[] raw,Class<T> type){
  try{
   var arguments=requestJson.readTree(raw).required("Arguments");
   if(type==PermissionProposalService.Change.class && "RENEW_EXPIRY".equals(arguments.path("operation").asText())){
    boolean hasFrom=arguments.has("from");
    if(arguments.size()!=(hasFrom?3:2)||!arguments.path("until").isTextual()||hasFrom&&!arguments.get("from").isTextual())throw new IllegalArgumentException("AUTH_RENEW_DATE_ONLY");
    java.time.Instant.parse(arguments.get("until").textValue());
    if(hasFrom)java.time.Instant.parse(arguments.get("from").textValue());
   }
   if(type==PermissionProposalService.Change.class){
    for(var revision:arguments.path("capabilityRevisions"))CapabilityRevision.requireJsonInteger(revision);
    if(arguments.has("entries")||"INSTALL_CSV_POLICY".equals(arguments.path("operation").asText()))validateInstallation(arguments);
   }
   return admin.parse(arguments,type);
  }catch(java.io.IOException | java.time.format.DateTimeParseException e){throw new IllegalArgumentException("invalid body",e);}
 }
 static void validateInstallation(com.fasterxml.jackson.databind.JsonNode arguments){
   var entries=arguments.path("entries");
   if(!"INSTALL_CSV_POLICY".equals(arguments.path("operation").asText())||arguments.size()!=3||!arguments.path("reason").isTextual()||!entries.isArray()||entries.isEmpty()||entries.size()>32)
    throw new IllegalArgumentException("AUTH_POLICY_ENTRIES_INVALID");
   for(var entry:entries){
    if(entry.has("entries")||!entry.path("reason").isTextual())throw new IllegalArgumentException("AUTH_POLICY_ENTRIES_INVALID");
    for(var revision:entry.path("capabilityRevisions"))CapabilityRevision.requireJsonInteger(revision);
   }
 }
 private PermissionDelegationVerifier.Delegated caller(HttpServletRequest r,byte[] raw,String cap){return verifier.verify(r.getHeader("X-OUF-Authorization-Receipt"),r.getRequestURI(),cap,raw);}
 @PostMapping("/read") Object read(@RequestBody byte[] raw,HttpServletRequest r){var p=caller(r,raw,PermissionProposalService.READ).principal();var q=body(raw,Query.class);if("EXPIRY".equals(q.view())||"ROLES".equals(q.view())||"CAPABILITIES".equals(q.view())){if(q.subjectId()!=null||q.externalRoleRef()!=null||q.limit()!=null||q.after()!=null||q.policyRef()!=null)throw new IllegalArgumentException("catalogue view does not accept grant filters");if("EXPIRY".equals(q.view()))return service.expiry(p);return "ROLES".equals(q.view())?service.roleCatalogue(p):service.humanCapabilities(p);}if(q.view()!=null&&!"GRANTS".equals(q.view()))throw new IllegalArgumentException("invalid view");return service.access(p,q.subjectId(),q.externalRoleRef(),q.limit()==null?100:q.limit(),q.after(),q.policyRef());}
 @PostMapping("/propose") Object propose(@RequestBody byte[] raw,HttpServletRequest r){var d=caller(r,raw,PermissionProposalService.PROPOSE);return service.propose(d.principal(),body(raw,PermissionProposalService.Change.class),d.idempotencyKey());}
 @PostMapping("/status") Object status(@RequestBody byte[] raw,HttpServletRequest r){var p=caller(r,raw,PermissionProposalService.STATUS).principal();var q=body(raw,Status.class);if(q.proposalId()==null)throw new IllegalArgumentException("proposalId required");return service.status(p,q.proposalId());}
 @ExceptionHandler(SecurityException.class) ResponseEntity<?> denied(){return ResponseEntity.status(403).body(java.util.Map.of("code","AUTH_OWNER_RECEIPT_INVALID"));}
}
