package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.BootstrapAdministrator;
import it.comune.trieste.ouf.onboarding.application.Configured;
import it.comune.trieste.ouf.onboarding.application.ManagedFileLimits;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** A separate, purpose-bound owner receipt. The signing key is never distributed to MCP. */
@Component
public class PermissionDelegationVerifier implements Configured.Owner {
 static final String MANAGED_CREATE_CAPABILITY="ouf.managed-source.onboarding.create";
 private static final String MANAGED_CREATE_PATH="/api/internal/v1/onboarding/managed-file-mcp/create";
 private static final int DEFAULT_MAX_BODY_BYTES=65_536;
 private final ObjectMapper json;private final String issuer,audience,workload;private final Configured<byte[]> key;
 @Value("${ouf.onboarding.row-model.semantic-client:}") private String semantic;
 public record Delegated(PrincipalContext principal,String idempotencyKey){}
 public record Receipt(int v,String purpose,String method,String path,String bodyHash,String capability,long iat,long exp,String issuer,String audience,String workload,String subject,String tenant,String acr,String roles,String scope,String idempotencyKey){}
 /** The Gateway authenticates stream metadata; the owner must independently hash and count the bytes. */
 public record UploadReceipt(int v,String purpose,String method,String path,String capability,String expectedHash,long expectedLength,String fileId,long iat,long exp,String issuer,String audience,String workload,String subject,String tenant,String acr,String roles,String scope,String idempotencyKey){}
 public record DelegatedUpload(PrincipalContext principal,String idempotencyKey,String fileId,String expectedHash,long expectedLength,String mediaType){}
 public PermissionDelegationVerifier(ObjectMapper json,@Value("${ouf.authorization.delegation.key-file:}") String file,@Value("${ouf.iam.issuer:}") String issuer,@Value("${ouf.iam.audience:}") String audience,@Value("${ouf.authorization.delegation.workload:ouf-mcp-server}") String workload){
  this.json=json.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);this.issuer=issuer;this.audience=audience;this.workload=workload;
  key=file.isBlank()?null:Configured.each("AGENT_REQUESTS",()->{
   String value=Configured.text(Path.of(file),1024);
   if(!value.matches("[0-9a-fA-F]{64}"))throw new IllegalArgumentException("invalid authorization owner key");
   return value.getBytes(StandardCharsets.US_ASCII);
  });
 }
 @Override public List<Configured<?>> configured(){return key==null?List.of():List.of(key);}
 /** Without the key nothing is accepted. While its file is missing the answer is a wait and not a refusal. */
 private SecretKeySpec key(){
  if(key==null)throw denied();
  return new SecretKeySpec(key.get(),"HmacSHA256");
 }
 private SecurityException denied(){return new SecurityException("AUTH_OWNER_RECEIPT_INVALID");}
 public Delegated verify(String proof,String path,String capability,byte[] body){
  return verifyBound(proof,path,capability,body,"authorization-proposal-owner","ouf-authorization-owner-v1.",DEFAULT_MAX_BODY_BYTES);
 }
 /** Managed-file receipts use a distinct purpose and MAC domain. */
 public Delegated verifyManagedFile(String proof,String path,String capability,byte[] body){
  int limit=MANAGED_CREATE_CAPABILITY.equals(capability) && MANAGED_CREATE_PATH.equals(path)
      ? ManagedFileLimits.MAX_MAPPING_ENVELOPE_BYTES : DEFAULT_MAX_BODY_BYTES;
  return verifyBound(proof,path,capability,body,"managed-file-owner","ouf-managed-file-owner-v1.",limit);
 }
 /** Generic source revisions cannot reuse a managed-file or authorization receipt. */
 public Delegated verifySourceRevision(String proof,String path,String capability,byte[] body){
  return verifyBound(proof,path,capability,body,"source-revision-owner","ouf-source-revision-owner-v1.",DEFAULT_MAX_BODY_BYTES);
 }
 /** Source API owner routes (ouf.source-api.v1 §7): their own purpose and MAC domain, bound to path, capability and body. */
 public Delegated verifySourceApi(String proof,String path,String capability,byte[] body){
  int limit="/api/internal/v2/onboarding/row-model/propose".equals(path)
      && "ouf.managed-source.onboarding.review.prepare".equals(capability)?2*1024*1024:DEFAULT_MAX_BODY_BYTES;
  return verifyBound(proof,path,capability,body,"source-api-owner","ouf-source-api-owner-v1.",limit);
 }
 /** A distinct MAC domain prevents JSON-command receipts from authorizing a CSV stream. */
 public DelegatedUpload verifyManagedUpload(String proof,String path,String contentType){
  try{
   if(issuer.isBlank()||audience.isBlank()||proof==null||proof.length()>16384)throw denied();
   var parts=proof.split("\\.",-1);
   if(parts.length!=2||!parts[0].matches("[A-Za-z0-9_-]+")||!parts[1].matches("[A-Za-z0-9_-]+"))throw denied();
   var mac=Mac.getInstance("HmacSHA256");mac.init(key());
   byte[] signature=Base64.getUrlDecoder().decode(parts[1]);
   int version=1;
   if(!MessageDigest.isEqual(mac.doFinal(("ouf-managed-file-upload-v1."+parts[0]).getBytes(StandardCharsets.US_ASCII)),signature)) {
     version=2;
     if(!MessageDigest.isEqual(mac.doFinal(("ouf-managed-file-upload-v2."+parts[0]).getBytes(StandardCharsets.US_ASCII)),signature))throw denied();
   }
   var payload=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(Base64.getUrlDecoder().decode(parts[0]));
   String mediaType="text/csv";
   if(version==2){
     var signed=payload.remove("mediaType");
     if(signed==null||!signed.isTextual())throw denied();
     mediaType=signed.textValue();
   }
   if(!mediaType.equals(contentType)||!payload.path("v").isIntegralNumber())throw denied();
   var r=json.treeToValue(payload,UploadReceipt.class);
   long now=Instant.now().getEpochSecond();String capability="ouf.managed-source.file.upload";
   if(r.v()!=version||!"managed-file-upload-owner".equals(r.purpose())||!"POST".equals(r.method())
       ||!path.equals(r.path())||!capability.equals(r.capability())
       ||r.iat()>now||r.exp()<=now||r.exp()<=r.iat()||r.exp()-r.iat()>30
       ||!issuer.equals(r.issuer())||!audience.equals(r.audience())||!workload.equals(r.workload())
       ||r.expectedHash()==null||!r.expectedHash().matches("sha256:[0-9a-f]{64}")
       ||r.expectedLength()<1
       ||r.fileId()==null||!r.fileId().matches("file_[A-Za-z0-9_-]{1,128}")
       ||r.idempotencyKey()==null||r.idempotencyKey().isBlank()||r.idempotencyKey().length()>128
       ||r.subject()==null||r.subject().isBlank()||r.tenant()==null||r.tenant().isBlank()
       ||r.acr()==null||r.acr().isBlank())throw denied();
   var roles=new TreeSet<String>();
   if(r.roles()!=null&&!r.roles().isEmpty())for(String role:r.roles().split(" ",-1)){
    if(!BootstrapAdministrator.validRole(role)||!roles.add(role)||roles.size()>32)throw denied();
   }
   if(r.scope()==null||r.scope().length()>8192)throw denied();
   var scopes=new HashSet<>(Arrays.asList(r.scope().split(" +")));
   if(!scopes.contains(capability))throw denied();
   var principal=new PrincipalContext(r.subject(),r.tenant(),PrincipalContext.ActorType.HUMAN,r.workload(),r.acr(),r.issuer(),r.audience(),scopes,new PrincipalContext.IdentityClaims(roles,r.acr(),Set.of(),null));
   return new DelegatedUpload(principal,r.idempotencyKey(),r.fileId(),r.expectedHash(),r.expectedLength(),mediaType);
  }catch(DomainFailure wait){throw wait;}
  catch(Exception e){throw denied();}
 }
 private Delegated verifyBound(String proof,String path,String capability,byte[] body,String purpose,String macDomain,int maxBodyBytes){
  return verifyBound(proof,path,capability,body,purpose,macDomain,maxBodyBytes,"POST",capability);
 }
 public PrincipalContext verifyMeaning(String proof,String path,byte[] body){
  var delegated=verifyBound(proof,path,it.comune.trieste.ouf.onboarding.application.MeaningMetadata.VERIFY,
      body,"source-api-owner","ouf-source-api-owner-v1.",DEFAULT_MAX_BODY_BYTES,"POST",
      it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.READ);
  return delegated.principal();
 }
 public PrincipalContext verifyCsvGet(String proof,String target){
  if(target==null)throw denied();
  String pin=it.comune.trieste.ouf.onboarding.application.RowCsvPractice.PIN;
  int query=target.indexOf('?');
  // The receipt binds the service operation. Only these two reads use a different HUMAN scope.
  String humanScope=switch(query<0?target:target.substring(0,query)){
   case RowModelApi.PIN_PATH,RowModelApi.SOURCE_PATH -> "ouf.managed-source.preview";
   default -> pin;
  };
  var delegated=verifyBound(proof,target,pin,new byte[0],"source-api-owner","ouf-source-api-owner-v1.",0,"GET",humanScope);
  if(delegated.idempotencyKey()!=null)throw denied();
  return delegated.principal();
 }
 private Delegated verifyBound(String proof,String path,String capability,byte[] body,String purpose,String macDomain,int maxBodyBytes,String method,String humanScope){
  var r=signed(proof,path,capability,body,purpose,macDomain,maxBodyBytes,method,workload);
  try{
   var roles=new TreeSet<String>();if(r.roles()!=null&&!r.roles().isEmpty())for(String role:r.roles().split(" ",-1)){if(!BootstrapAdministrator.validRole(role)||!roles.add(role)||roles.size()>32)throw denied();}
   if(r.scope()==null||r.scope().length()>8192)throw denied();var scopes=new HashSet<>(Arrays.asList(r.scope().split(" +")));if(!scopes.contains(humanScope))throw denied();
   return new Delegated(new PrincipalContext(r.subject(),r.tenant(),PrincipalContext.ActorType.HUMAN,r.workload(),r.acr(),r.issuer(),r.audience(),scopes,new PrincipalContext.IdentityClaims(roles,r.acr(),Set.of(),null)),r.idempotencyKey());
  }catch(Exception e){throw denied();}
 }

 // The Gateway token is for verification. The original Semantic caller has only the evidence read scope.
 void verifyCurrent(String proof,byte[] body,JsonNode args,String tenant){
  if(semantic==null || semantic.isBlank() || semantic.equals(workload)) throw denied();
  var r=signed(proof,RowModelApi.PATH+"/meaning-metadata/current","ouf.onboarding.meaning-metadata.current",
      body,"source-api-owner","ouf-source-api-owner-v1.",4096,"POST",semantic);
  if(!tenant.equals(r.tenant()) || !tenant.equals(args.path("tenantId").textValue())
      || r.subject()==null || r.subject().isBlank() || !"".equals(r.roles()) || r.acr()!=null
      || !it.comune.trieste.ouf.onboarding.application.RowCsvPractice.EVIDENCE.equals(r.scope())
      || r.idempotencyKey()==null || !r.idempotencyKey().equals(args.path("operationId").textValue())) throw denied();
 }

 private Receipt signed(String proof,String path,String capability,byte[] body,String purpose,String macDomain,
                        int maxBodyBytes,String method,String expectedWorkload){
  try{
   if(issuer.isBlank()||audience.isBlank()||proof==null||proof.length()>16384||body.length>maxBodyBytes)throw denied();
   var parts=proof.split("\\.",-1);if(parts.length!=2||!parts[0].matches("[A-Za-z0-9_-]+")||!parts[1].matches("[A-Za-z0-9_-]+"))throw denied();
   var mac=Mac.getInstance("HmacSHA256");mac.init(key());
   if(!MessageDigest.isEqual(mac.doFinal((macDomain+parts[0]).getBytes(StandardCharsets.US_ASCII)),Base64.getUrlDecoder().decode(parts[1])))throw denied();
   var reader=json.readerFor(Receipt.class);
   if(!expectedWorkload.equals(workload)) reader=reader.with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
       .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
   Receipt r=reader.readValue(Base64.getUrlDecoder().decode(parts[0]));
   var now=Instant.now().getEpochSecond();
   if(r.v()!=1||!purpose.equals(r.purpose())||!method.equals(r.method())||!path.equals(r.path())||!capability.equals(r.capability())||r.iat()>now||r.exp()<=now||r.exp()<=r.iat()||r.exp()-r.iat()>30||!issuer.equals(r.issuer())||!audience.equals(r.audience())||!expectedWorkload.equals(r.workload())||!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)).equals(r.bodyHash()))throw denied();
   return r;
  }catch(DomainFailure wait){throw wait;}
  catch(Exception e){throw denied();}
 }
}
