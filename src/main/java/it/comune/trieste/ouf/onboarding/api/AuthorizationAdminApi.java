package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationAdminService;
import it.comune.trieste.ouf.onboarding.authorization.CapabilityRevision;
import it.comune.trieste.ouf.onboarding.authorization.PermissionProposalService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/trusted-human/v1/authorization")
public class AuthorizationAdminApi {
 private final AuthorizationAdminService service;
 private final ObjectReader requestJson;
 private final PermissionProposalService proposals;
 public AuthorizationAdminApi(AuthorizationAdminService service,ObjectMapper json,PermissionProposalService proposals){
  this.proposals=proposals;
  this.service=service;
  this.requestJson=json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
 }
 private JsonNode body(byte[] raw){return body(raw,requestJson);}
 private JsonNode body(byte[] raw,ObjectReader reader){
  try{return reader.readTree(raw);}
  catch(IOException e){throw new IllegalArgumentException("invalid body",e);}
 }
 private AuthorizationAdminService.Actor actor(HttpServletRequest r,boolean write){
  try{
   if(service.bootstrapOpen()){
    var p=ServletAuthorization.principal(r).context();
    if(p.actorType()!=PrincipalContext.ActorType.HUMAN)throw new SecurityException("HUMAN_REQUIRED");
    if(!p.scopes().contains("authorization.bootstrap"))throw new SecurityException("AUTH_BOOTSTRAP_SCOPE_REQUIRED");
    service.requireBootstrapPrincipal(p);
    if(write)TrustedWriteProof.require(r);
    return new AuthorizationAdminService.Actor(p.subjectId(),p.tenantId(),p.actorType().name(),"bootstrap:iam",UUID.randomUUID().toString(),p);
   }
   var principal=ServletAuthorization.principal(r).context();
   if(service.isSuperadmin(principal)){
    if(write)TrustedWriteProof.require(r);
    return new AuthorizationAdminService.Actor(principal.subjectId(),principal.tenantId(),principal.actorType().name(),"superadmin:protected",UUID.randomUUID().toString(),principal);
   }
   var c=ServletAuthorization.require(r,"authorization.policy.admin",true);
   if(write)TrustedWriteProof.require(r);
   return new AuthorizationAdminService.Actor(c.principal().subjectId(),c.principal().tenantId(),c.principal().actorType().name(),c.decisionRef(),UUID.randomUUID().toString(),c.principal());
  }catch(SecurityException e){throw new ResponseStatusException(HttpStatus.FORBIDDEN,e.getMessage());}
 }
 private long revision(String etag){if(etag==null||!etag.matches("\"[0-9]+\""))throw new ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED,"AUTH_ETAG_REQUIRED");try{return Long.parseLong(etag.substring(1,etag.length()-1));}catch(NumberFormatException e){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"AUTH_ETAG_INVALID");}}
 private ResponseEntity<AuthorizationAdminService.Draft> response(AuthorizationAdminService.Draft d){return ResponseEntity.ok().eTag(Long.toString(d.revision())).body(d);}
 @PostMapping(value="/permission-proposals",consumes=MediaType.APPLICATION_JSON_VALUE)
 ResponseEntity<?> prepare(@RequestBody byte[] raw,@RequestHeader("Idempotency-Key") String key,HttpServletRequest r){
  TrustedWriteProof.require(r);
  var input=body(raw,requestJson.with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS));
  if(input==null||input.size()!=1)throw new IllegalArgumentException("AUTH_INSTALLATION_REQUIRED");
  var arguments=input.required("Arguments");
  PermissionProposalApi.validateInstallation(arguments);
  var change=service.parse(arguments,PermissionProposalService.Change.class);
  return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
      proposals.prepareInstallation(ServletAuthorization.principal(r).context(),change,key));
 }
 @GetMapping("/permission-proposals/{id}")
 ResponseEntity<?> installationStatus(@PathVariable UUID id,HttpServletRequest r){
  return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
      proposals.installationStatus(ServletAuthorization.principal(r).context(),id));
 }
 public record Registration(String ownerRef,CapabilityDescriptor descriptor){}
 @PostMapping(value="/capabilities",consumes={MediaType.APPLICATION_JSON_VALUE,"application/*+json"})
 @ResponseStatus(HttpStatus.CREATED) void register(@RequestBody byte[] raw,HttpServletRequest r){
  var input=body(raw);
  var a=actor(r,true);
  CapabilityRevision.requireJsonInteger(input.path("descriptor").path("revision"));
  var body=service.parse(input,Registration.class);
  service.register(body.ownerRef(),body.descriptor(),a);
 }
 private PolicyBundle policy(JsonNode input){
  for(var descriptor:input.path("capabilities"))CapabilityRevision.requireJsonInteger(descriptor.path("revision"));
  return service.parse(input,PolicyBundle.class);
 }
 @GetMapping("/capabilities")
 ResponseEntity<?> capabilities(@RequestParam(defaultValue="100") int limit,@RequestParam(defaultValue="0") int offset,HttpServletRequest r){
  actor(r,false);
  var page=service.capabilityPage(limit,offset);
  return ResponseEntity.ok().cacheControl(CacheControl.noStore())
      .header("X-OUF-Has-More",Boolean.toString(page.more())).body(page.items());
 }
 @PostMapping(value="/policies",consumes={MediaType.APPLICATION_JSON_VALUE,"application/*+json"})
 ResponseEntity<?> create(@RequestBody byte[] raw,HttpServletRequest r){
  var input=body(raw);
  var a=actor(r,true);
  return response(service.create(policy(input),a));
 }
 @GetMapping("/policies/active") ResponseEntity<?> active(HttpServletRequest r){var a=actor(r,false);return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.activePolicy(a));}
 @GetMapping("/policies/{id}") ResponseEntity<?> get(@PathVariable UUID id,HttpServletRequest r){var a=actor(r,false);return response(service.get(id,a));}
 @PutMapping(value="/policies/{id}",consumes={MediaType.APPLICATION_JSON_VALUE,"application/*+json"})
 ResponseEntity<?> replace(@PathVariable UUID id,@RequestHeader(value="If-Match",required=false) String etag,@RequestBody byte[] raw,HttpServletRequest r){
  var input=body(raw);
  var a=actor(r,true);
  return response(service.replace(id,revision(etag),policy(input),a));
 }
 @DeleteMapping("/policies/{id}") ResponseEntity<?> abandon(@PathVariable UUID id,@RequestHeader(value="If-Match",required=false) String etag,HttpServletRequest r){var a=actor(r,true);return response(service.abandon(id,revision(etag),a));}
 @PutMapping(value="/policies/{id}/grants/{grantId}",consumes={MediaType.APPLICATION_JSON_VALUE,"application/*+json"})
 ResponseEntity<?> grant(@PathVariable UUID id,@PathVariable String grantId,@RequestHeader(value="If-Match",required=false) String etag,@RequestBody byte[] raw,HttpServletRequest r){
  var input=body(raw);
  var a=actor(r,true);
  return response(service.grant(id,revision(etag),grantId,service.parse(input,Grant.class),a));
 }
 @DeleteMapping("/policies/{id}/grants/{grantId}") ResponseEntity<?> revoke(@PathVariable UUID id,@PathVariable String grantId,@RequestHeader(value="If-Match",required=false) String etag,HttpServletRequest r){var a=actor(r,true);return response(service.grant(id,revision(etag),grantId,null,a));}
 @PostMapping("/policies/{id}:publish") ResponseEntity<?> publish(@PathVariable UUID id,@RequestHeader(value="If-Match",required=false) String etag,HttpServletRequest r){var a=actor(r,true);return response(service.publish(id,revision(etag),a));}
}
