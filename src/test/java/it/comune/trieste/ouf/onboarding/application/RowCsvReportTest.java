package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class RowCsvReportTest {

  @Test void readMutationsDoNotReleaseRestrictedDetails() throws Exception {
    int tested=0;
    for (var mutation:JSON.readTree(java.nio.file.Files.readAllBytes(RowCsvLocalKeyTest.ROOT.resolve("mutazioni.json")))) {
      if (!"read".equals(mutation.path("stage").asText()) || !"ROW_DENIED".equals(mutation.path("expectedCode").asText())) continue;
      tested++;
      var context=mutation.get("context");
      var v=RowCsvLocalKeyTest.patched(mutation);
      var mapping=v.at("/revision1/mapping");
      var tenant=v.path("tenant").asText();
      var actor=new PrincipalContext(context.path("owner").asBoolean()?"reader":"other",tenant,
          PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of(RowExchange.READ));
      var registry=mock(AuthorizationPolicyRegistry.class);
      var envelopes=mock(RuntimePublicationEnvelope.class);
      when(envelopes.tenant()).thenReturn(tenant);
      var exchange=new RowExchange(null,registry,envelopes,"ing","udp");
      var now=Instant.now();
      var descriptors=List.of(new CapabilityDescriptor(RowExchange.READ,"READ",RowExchange.READ,Set.of(actor.actorType())));
      var grants=new ArrayList<Grant>();
      for(String effect:context.path("deny").asBoolean()?List.of("ALLOW","DENY"):List.of("ALLOW")) {
        var rule=new GrantConstraints(effect,null,"published-configuration",null,
            Map.of("sourceRef",context.path("sourceId").asText()),RowModel.strings(context.get("allowedDataLabels")),
            null,null,null,null);
        grants.add(new Grant(effect,RowExchange.READ,context.path("tenant").asText(),"reader",null,null,
            now.minusSeconds(60),context.path("valid").asBoolean()?now.plusSeconds(600):now,rule));
      }
      var policy=new PolicyBundle("bundle",1,now,descriptors,grants);
      when(registry.authorizeActive(eq(actor),any(),eq(RowExchange.READ),eq("READ"),any()))
          .thenAnswer(call->AuthorizationPolicy.evaluate(policy,actor,call.getArgument(1),RowExchange.READ,"READ",call.getArgument(4)));
      var event=JSON.createObjectNode();
      boolean distinct="DISTINCT".equals(context.path("operation").asText());
      String field=distinct?"titolo":"id_sede";
      if (distinct) {
        var leaf=(ObjectNode)RowModel.index(mapping.get("include"),"field").get(field);
        leaf.putObject("codelist").put("codelistRef","urn:fixture:titoli").put("period","2026");
      }
      for(var key:List.of("measures","anomalies","reviews")) event.putArray(key).addObject().put("field",field);
      var report=JSON.createObjectNode();
      exchange.filterReport(actor,mapping,event,report);
      if (distinct) {
        assertThat(report.at("/reviews/0/field").asText()).isEqualTo(field);
        var gateway=mock(RowGateway.class);
        var semantic=mock(RowSemantic.class);
        var access=mock(CsvExecutionAccess.class);
        String source=mapping.at("/scope/sourceId").asText();
        when(access.practice(source)).thenReturn(true,false);
        when(semantic.catalog(tenant)).thenReturn(new RowSemantic.Release(mapping.at("/model/catalog"),mapping.get("generation")));
        ReflectionTestUtils.setField(exchange,"access",access);
        ReflectionTestUtils.setField(exchange,"gateway",gateway);
        ReflectionTestUtils.setField(exchange,"semantic",semantic);
        exchange.addProposals(actor,source,mapping,event,report);
        assertThat(report.path("assessmentUnavailable").asBoolean()).isTrue();
        assertThat(report.has("proposals")).isFalse();
        verifyNoInteractions(gateway);
        // Same filtered review outside the CSV execution grant must reach the evidence check.
        exchange.addProposals(actor,source,mapping,event,report);
        verify(gateway).authorized(eq(actor),any(),eq(event.at("/reviews/0")),eq(mapping.at("/include/1/codelist")));
      } else {
        for(var key:List.of("measures","anomalies","reviews"))
          assertThat(report.path(key)).as(mutation.path("id").asText()).isEmpty();
      }
    }
    assertThat(tested).isEqualTo(6);
  }

  @Test void reportChecksEachLabelExpiryDenyAndDependencies() {
    var registry=mock(AuthorizationPolicyRegistry.class);
    var envelopes=mock(RuntimePublicationEnvelope.class);
    when(envelopes.tenant()).thenReturn("tenant");
    var exchange=new RowExchange(null,registry,envelopes,"ing","udp");
    var actor=new PrincipalContext("reader","tenant",PrincipalContext.ActorType.HUMAN,null,
        "acr","issuer","audience",Set.of(RowExchange.READ));
    var now=Instant.now();
    var descriptors=List.of(new CapabilityDescriptor(RowExchange.READ,"READ",RowExchange.READ,Set.of(actor.actorType())));
    var grants=new ArrayList<Grant>();
    var bundle=JSON.createObjectNode();
    bundle.putObject("scope").put("sourceId","source");
    bundle.putObject("source").put("mode","CSV");
    bundle.putObject("roots").put("dataset",RowV2.DATASET);
    bundle.putObject("model").put("revision",2);
    var event=JSON.createObjectNode().put("rows",42);
    for(var key:List.of("measures","anomalies","reviews")) event.putArray(key);
    for (String field:List.of("public","granted","expired","denied","derived")) {
      boolean open=field.equals("public");
      String label=open?"OPEN":"RESTRICTED";
      var leaf=bundle.withArray("include").addObject().put("field",field).put("action","INCLUDE")
          .put("policyRef",RowV2.CSV_POLICY).put("dataAccessLabel",label)
          .put("accessReason",open?RowV2.OPEN_REASON:RowV2.RESTRICTED_REASON);
      leaf.putObject("target").put("propertyIri","urn:"+field).put("role","PROPERTY").put("node","record");
      var deps=leaf.putArray("dependsOn");
      if(field.equals("derived")) deps.add("denied");
      for (var key:List.of("measures","anomalies","reviews")) event.withArray(key).addObject().put("field",field);
      for (String effect:field.equals("denied")?List.of("ALLOW","DENY"):List.of("ALLOW")) {
        var rule=new GrantConstraints(effect,null,"published-configuration",null,
            Map.of("sourceRef","source","field",field,"propertyIri","urn:"+field,"revisionRef","2"),
            Set.of(label),null,null,null,null);
        grants.add(new Grant(field+effect,RowExchange.READ,"tenant","reader",null,null,now.minusSeconds(60),
            field.equals("expired")?now:now.plusSeconds(600),rule));
      }
    }
    var policy=new PolicyBundle("bundle",1,now,descriptors,grants);
    when(registry.authorizeActive(eq(actor),any(),eq(RowExchange.READ),eq("READ"),any()))
        .thenAnswer(call->AuthorizationPolicy.evaluate(policy,actor,call.getArgument(1),RowExchange.READ,"READ",call.getArgument(4)));
    var report=JSON.createObjectNode();
    exchange.filterReport(actor,bundle,event,report);
    assertThat(report.path("assessmentUnavailable").asBoolean()).isTrue();
    assertThat(report.has("rows")).isFalse();
    for(var key:List.of("measures","anomalies","reviews"))
      assertThat(report.path(key)).extracting(x->x.path("field").asText()).containsExactly("public","granted");
  }
}
