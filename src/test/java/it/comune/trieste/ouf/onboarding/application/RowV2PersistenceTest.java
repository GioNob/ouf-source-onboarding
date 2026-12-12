package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import static it.comune.trieste.ouf.onboarding.application.RowV2ContractTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
class RowV2PersistenceTest {
  @Autowired JdbcClient db;
  @Autowired TransactionTemplate tx;

  private static PrincipalContext worker(String tenant,String id,String scope) {
    return new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,id,"acr","issuer","audience",Set.of(scope));
  }

  @Test void exactHistoricalPairCommitReplayAndDivergentPins() throws Exception {
    verifyInventory();
    var b=fixture("esempi/bundle-attesa");
    var event=fixture("esempi/esito");
    var m=model("attesa");
    var tenant=b.at("/scope/tenant").asText();
    var source=b.at("/scope/sourceId").asText();
    var ref=b.at("/scope/bundleRef").asText();
    var publication=UUID.randomUUID();
    var version=UUID.fromString(b.get("onboardingVersionId").asText());
    var nativeDoc=JSON.createObjectNode().put("bundleId",ref.substring(0,ref.indexOf(':')))
        .put("bundleVersion",b.at("/scope/bundleVersion").asText()).put("configurationHash",b.path("configurationHash").asText());
    var access=mock(AuthorizationPolicyRegistry.class);
    when(access.authorizeActive(any(),any(),anyString(),anyString(),any()))
        .thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    var codec=new RuntimePublicationEnvelope(JSON,tenant,MAX_BYTES);
    var exchange=new RowExchange(db,access,codec,"i","u");
    var ingest=worker(tenant,"i",RowExchange.WRITE);
    var udp=worker(tenant,"u",RowExchange.READ);
    var catalog=fixture("catalogo");
    tx.executeWithoutResult(status -> {
      db.sql("""
          insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
          values(:s,'Fixture','EXTERNAL_API','PULL','fixture')
          """).param("s",source).update();
      db.sql("""
          insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration_hash,frozen_at)
          values(:id,:s,1,'SUPERSEDED',:h,clock_timestamp())
          """).param("id",version).param("s",source).param("h",b.path("configurationHash").asText()).update();
      db.sql("""
          insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,bundle_version,
            bundle,checksum,active,effective_from) values(:p,:s,:v,1,cast(:b as jsonb),:h,false,clock_timestamp())
          """).param("p",publication).param("s",source).param("v",version).param("b",canonical(nativeDoc))
          .param("h",ref.substring(ref.lastIndexOf("sha256:"))).update();
      db.sql("""
          insert into ouf_onboarding.row_mapping_bundle(bundle_ref,publication_id,tenant_id,source_id,analysis_id,
            bundle_hash,receipt_ref,artifact,approved_model,manifest) values(:ref,:id,:t,:s,:a,:h,:r,:b,:m,:manifest)
          """).param("ref",ref).param("id",publication).param("t",tenant).param("s",source)
          .param("a",UUID.fromString(m.path("analysisId").asText())).param("h",b.path("bundleHash").asText())
          .param("r",m.at("/result/approval/receiptRef").asText()).param("b",canonical(b))
          .param("m",canonical(m)).param("manifest",canonical(catalog)).update();
      assertThat(exchange.resolve(udp,ref)).isEqualTo(b);
      assertThatThrownBy(() -> exchange.resolve(ingest,ref)).isInstanceOf(SecurityException.class);
      assertThatThrownBy(() -> exchange.receive(worker(tenant,"u",RowExchange.WRITE),event)).isInstanceOf(SecurityException.class);
      assertThatThrownBy(() -> exchange.resolve(worker("other","u",RowExchange.READ),ref)).isInstanceOf(SecurityException.class);
      var first=exchange.receive(ingest,event);
      var replay=new RowExchange(db,access,codec,"i","u").receive(ingest,event);
      assertThat(first.duplicate()).isFalse();
      assertThat(replay.duplicate()).isTrue();
      assertThat(first.receiptRef()).isEqualTo(replay.receiptRef());
      var changed=event.deepCopy();
      ((ObjectNode)changed.get("lot")).put("sequenceNo",11);
      changed.remove("outcomeHash");
      changed.put("outcomeHash",hash(changed));
      assertThat(exchange.receive(ingest,changed)).isNull();
      assertThat(db.sql("select count(*) from ouf_onboarding.row_lot_conflict where lot_key=:k")
          .param("k",LotOutcome.key(event.get("lot"))).query(Integer.class).single()).isOne();
      when(access.authorizeActive(any(),any(),anyString(),anyString(),any()))
          .thenReturn(new AuthorizationDecision(false,"DENY","test","test",1));
      assertThatThrownBy(() -> exchange.resolve(udp,ref)).isInstanceOf(SecurityException.class);
      status.setRollbackOnly();
    });
  }
}
