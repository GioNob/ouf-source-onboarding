package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.time.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
    "${ouf.onboarding.row-model.csv-version-enabled:false} or ${ouf.onboarding.row-model.references-enabled:false}")
final class CsvHumanDelegation implements Configured.Owner {
  static final String PATH="/api/internal/v1/udp/csv-version/differences";
  static final String DOMAIN="ouf-onboarding-human-delegation-v1.";
  private final Configured<byte[]> key;
  private final String audience;

  CsvHumanDelegation(@Value("${ouf.authorization.onboarding-delegation.key-file:}") String file,
      @Value("${ouf.authorization.onboarding-delegation.audience:}") String audience) {
    this.audience=audience;
    key=file.isBlank()?null:Configured.each("CSV_VERSION",()->{
      var value=Configured.text(Path.of(file),1024);
      require(value.matches("[0-9a-fA-F]{64}"),"CSV_AUTHORITY");
      return value.getBytes(StandardCharsets.US_ASCII);
    });
  }

  public List<Configured<?>> configured() { return key==null?List.of():List.of(key); }

  String sign(CsvHuman.Reviewer human,JsonNode start,ObjectNode query,byte[] bytes,String workload) {
    var binding=JSON.createObjectNode();
    for(String k:List.of("sourceId","practiceRef","revision")) binding.set(k,start.required(k));
    for(String k:List.of("comparisonRef","comparisonHash")) binding.set(k,query.required(k));
    return sign(human,start,query,bytes,workload,PATH,ManagedOnboardingReviewService.PREPARE,binding);
  }

  String reference(CsvHuman.Reviewer human,ObjectNode query,byte[] bytes,String workload,boolean preview) {
    return reference(human,query,bytes,workload,preview,null);
  }

  String reference(CsvHuman.Reviewer human,ObjectNode query,byte[] bytes,String workload,boolean preview,String keyId) {
    if(preview) ReferenceBindingV1.keysRequest(query);
    require(java.util.Arrays.equals(bytes,query.toString().getBytes(StandardCharsets.UTF_8)),ReferenceBindingV1.BAD);
    var start=query.required("binding");
    var binding=JSON.createObjectNode();
    for(String k:List.of("sourceId","practiceRef","revision","ruleId")) binding.set(k,start.required(k));
    if(preview) binding.set("configurationHash",start.required("configurationHash"));
    else {
      binding.set("expectedVersion",start.required("expectedVersion"));
      if("INSTALL".equals(query.path("action").textValue())) {
        require(keyId!=null && keyId.matches("sha256:[a-f0-9]{64}"),ReferenceBindingV1.BAD);
        binding.put("keyId",keyId);
      } else require("REVOKE".equals(query.path("action").textValue()) && keyId==null,ReferenceBindingV1.BAD);
      for(String k:List.of("decisionRef","previewHash")) binding.set(k,query.required(k));
    }
    return sign(human,start,query,bytes,workload,"/api/internal/v1/udp/row-model/onboarding/references"+(preview?"/preview":""),
        preview?ManagedOnboardingReviewService.PREPARE:RowModelService.REVIEW,binding);
  }

  private String sign(CsvHuman.Reviewer human,JsonNode start,ObjectNode query,byte[] bytes,String workload,
                      String path,String capability,ObjectNode binding) {
    if(key==null || audience.isBlank()) throw new SecurityException();
    human.active();
    var actor=human.actor();
    if(actor.claims()==null || actor.authenticationContextRef()==null || actor.authenticationContextRef().isBlank())
      throw new SecurityException();
    var roles=new TreeSet<>(actor.claims().externalRoleRefs());
    String scope=String.join(" ",new TreeSet<>(actor.scopes()));
    if(!actor.tenantId().equals(start.required("tenant").textValue()) || roles.size()>32 || scope.length()>8192
        || roles.stream().anyMatch(r->!it.comune.trieste.ouf.onboarding.authorization.BootstrapAdministrator.validRole(r))
        || !actor.scopes().containsAll(Set.of(ManagedOnboardingReviewService.READ,ManagedOnboardingReviewService.PREPARE))
        || (!path.endsWith("/references/preview") && !actor.scopes().contains(RowModelService.REVIEW))) throw new SecurityException();
    long now=Instant.now().getEpochSecond(), expiry=Math.min(now+30,human.expiresAt().getEpochSecond());
    if(expiry<=now) throw new SecurityException();
    try {
      var doc=JSON.createObjectNode().put("v",1).put("purpose","onboarding-human-delegation").put("method","POST")
          .put("path",path).put("bodyHash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
          .put("capability",capability).put("iat",now).put("exp",expiry)
          .put("issuer",actor.issuer()).put("audience",audience).put("workload",workload)
          .put("subject",actor.subjectId()).put("tenant",actor.tenantId()).put("client",human.client())
          .put("acr",actor.authenticationContextRef()).put("roles",String.join(" ",roles)).put("scope",scope)
          .put("requestHash",hash(query).substring(7)).put("correlationId",UUID.randomUUID().toString());
      doc.set("binding",binding);
      var encoder=Base64.getUrlEncoder().withoutPadding();
      String payload=encoder.encodeToString(canonical(doc).getBytes(StandardCharsets.UTF_8));
      var mac=Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key.get(),"HmacSHA256"));
      String header=payload+"."+encoder.encodeToString(mac.doFinal((DOMAIN+payload).getBytes(StandardCharsets.US_ASCII)));
      if(header.length()>16384) throw new SecurityException();
      return header;
    } catch(GeneralSecurityException invalid) { throw new SecurityException(); }
  }
}
