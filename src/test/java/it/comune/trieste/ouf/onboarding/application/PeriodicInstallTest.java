package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PeriodicInstallTest {
  private Map<String,Object> conversation(String state) {
    var service=new SourceApiCadence(null,null,null,null,null,null,1,true);
    var row=Map.<String,Object>of("publication_id",UUID.randomUUID(),"published",true,"install_state",state,
        "decided_at",java.sql.Timestamp.from(java.time.Instant.parse("2026-01-01T00:00:00Z")));
    return service.waiting(Map.of("practiceRef",UUID.randomUUID().toString()),row);
  }

  @Test void conversationWaitsForUdpEvenAfterLocalPublication() {
    var result=conversation("WAITING");
    assertThat(result.get("state")).isEqualTo("INSTALL_PENDING");
    assertThat(result.get("reasonCode")).isEqualTo("SOURCE_API_INSTALL_PENDING");
    assertThat(result.get("next").toString()).contains("in attesa","source.api.read").doesNotContain("ouf.ingestion.status");
    assertThat(conversation("ACK").get("next").toString()).contains("in attesa");
    assertThat(conversation("REFUSED").get("next").toString()).contains("BLOCKED","respinto","operatore");
  }

  @Test void longOutageStillPollsAndClosedApprovalsExplainWhy() {
    var pending=conversation("EXHAUSTED");
    assertThat(pending.get("state")).isEqualTo("INSTALL_PENDING");
    assertThat(pending.get("next").toString()).contains("continua a provare").doesNotContain("operatore");
    assertThat(conversation("EXPIRED").get("next").toString()).contains("scaduto");
    assertThat(conversation("REVOKED").get("next").toString()).contains("revocata");
  }

  @Test void knownInputsAreDeclaredOnceBeforeReview() {
    var plan=JSON.createObjectNode();
    var leaf=plan.putArray("leaves").addObject().put("action","INCLUDE").put("field","/x");
    leaf.putArray("dependsOn").add("/prior");
    var inputs=leaf.putObject("constructor").putArray("inputs");
    inputs.addObject().put("fieldName","/x");
    inputs.addObject().put("fieldName","/y");
    leaf.putObject("nativeList").put("listField","/list");
    var codes=leaf.putObject("codelist").put("criterion","PAIR").put("descriptionField","/description");
    codes.putObject("rule").putArray("routes").addObject().put("field","/code");
    RowDraft.periodicDependencies(plan);
    RowDraft.periodicDependencies(plan);
    assertThat(RowModel.strings(leaf.get("dependsOn"))).containsExactlyInAnyOrder("/prior","/y","/code","/list","/description");
    assertThat(leaf.get("dependsOn").size()).isEqualTo(5);
  }

  @Test void identityIsPinnedBeforeApprovalAndCsvIsUntouched() {
    var link=JSON.createObjectNode();
    var source=link.putObject("model").putObject("source").put("mode","CSV");
    source.putObject("projection").putArray("key").add("/id");
    var policy=link.putObject("policy").putObject("identity").put("strategyId","SOURCE")
        .put("strategyVersion","1").put("policyRef","ref");
    var config=JSON.createObjectNode();
    config.putObject("extractionProfile").putObject("runtime").putObject("udp");
    config.putObject("sourceObjectIdentityPolicy").putArray("sourceFields").add("id");
    var original=config.deepCopy();
    RowPublication.periodicIdentity(link,config);
    assertThat(config).isEqualTo(original);
    assertThat(OnboardingService.periodic(Map.of("configuration",Map.of("rowModel",link)))).isFalse();
    source.put("mode","SCHEMA");
    assertThat(OnboardingService.periodic(Map.of("configuration",Map.of("rowModel",link)))).isTrue();
    RowPublication.periodicIdentity(link,config);
    assertThat(config.at("/extractionProfile/runtime/udp/resolution")).isEqualTo(policy);
    policy.put("strategyVersion","2");
    assertThatThrownBy(()->RowPublication.periodicIdentity(link,config)).hasMessage("ROW_EXECUTION_PINS");
    source.putObject("projection").putArray("key").add("/other");
    assertThatThrownBy(()->RowPublication.periodicIdentity(link,original)).hasMessage("ROW_IDENTITY_KEY");
  }

  @Test void closingAColumnChangesInstallBeforeAnyLot() throws Exception {
    var model=RowV2ContractTest.model("attesa");
    var previous=RowV2ContractTest.fixture("esempi/bundle-attesa");
    var closed=(com.fasterxml.jackson.databind.node.ObjectNode)model.at("/plan/leaves/3");
    closed.put("action","EXCLUDE").put("verdict","ABSTAIN").put("reason","Chiusura richiesta dalla persona.");
    closed.remove(List.of("reader","target"));
    closed.putArray("dependsOn");
    closed.putArray("alternatives");
    var result=(com.fasterxml.jackson.databind.node.ObjectNode)model.get("result");
    result.set("binding",RowModel.binding(model));
    ((com.fasterxml.jackson.databind.node.ObjectNode)result.get("approval")).set("basisHash",result.at("/binding/basisHash"));
    var mapping=MappingBundleCompiler.compile(model,RowV2ContractTest.fixture("catalogo"),RowV2ContractTest.pins(previous));
    var candidate=JSON.createObjectNode();
    candidate.set("mapping",mapping);
    candidate.putObject("evidence").set("model",model);
    var install=RowLotCommands.install(UUID.randomUUID(),candidate,JSON.getNodeFactory().missingNode());
    assertThat(install.at("/candidate/mapping/include").size()).isEqualTo(previous.get("include").size()-1);
    assertThat(install.at("/candidate/mapping/include").toString()).doesNotContain("/nome");
    assertThat(install.at("/candidate/mapping/groups")).isEqualTo(previous.get("groups"));
  }

  @Test void outageUsesBoundedJitterAndHonoursLongerDelays() {
    assertThat(RowDelivery.outageDelay(new RowDelivery.Transient(0,503))).isEqualTo(900);
    assertThat(RowDelivery.outageDelay(new RowDelivery.Transient(3600,429))).isEqualTo(3600);
    int attempt=1;
    for(long base:new long[]{5,15,60,300,900,900})
      assertThat(RowDelivery.installDelay(attempt++,new RowDelivery.Transient(0))).isBetween(base,base+base/5);
    assertThat(RowDelivery.installDelay(2,new RowDelivery.Transient(3600,429))).isEqualTo(3600);
  }

  @Test void malformedDelayNeverTurnsAnOutageIntoRefusal() {
    for(int status:new int[]{408,425,429,500,502,503,504,599}) {
      var failure=RowRetry.unavailable(status,List.of("not a date"));
      assertThat(failure.retryAfter).isZero();
      assertThat(RowRetry.definitive(failure)).isFalse();
    }
    assertThat(RowRetry.definitive(new SecurityException())).isFalse();
    assertThat(RowRetry.definitive(new RowDelivery.Transient(0))).isFalse();
  }
}
