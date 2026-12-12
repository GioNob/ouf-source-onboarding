package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowModelContractTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(properties={"ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.semantic-client=verifier",
    "ouf.onboarding.source-api.conversation-enabled=true"})
class RowModelPostgresTest {
  @Autowired JdbcClient db;
  @Autowired RowModelService service;
  @Autowired RowModelArchive archive;
  @MockitoBean AuthorizationPolicyRegistry grants;
  @MockitoBean SourceApiService sources;

  @Test void ownerReadsOnlyMetadataAndFencesConcurrentThsAgainstFrozenHistory() throws Exception {
    var model = example("prima");
    var scope = new RowModelArchive.Scope(UUID.randomUUID(),UUID.randomUUID());
    String tenant = model.get("tenant").asText();
    var user = new PrincipalContext("author",tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        Set.of(RowModelService.PREPARE,RowModelService.READ,RowModelService.REVIEW));
    var worker = new PrincipalContext("service",tenant,PrincipalContext.ActorType.SERVICE,"verifier","acr","issuer","audience",
        Set.of(RowModelService.ATTEST));
    var allow = new AuthorizationDecision(true,"ALLOW","test","test",1);
    when(grants.authorizeActive(any(),any(),anyString(),anyString(),any())).thenReturn(allow);
    ((ObjectNode)model.at("/source/unitProfileRef")).put("profileId",UUID.randomUUID().toString());
    var pin = SourceUnitProfiles.Reference.parse(model.at("/source/unitProfileRef"));
    var id = model.at("/source/sourceId").asText();
    String binding = "gateway://sources/" + scope.practiceRef();
    db.sql("""
        insert into ouf_onboarding.api_conversation(practice_id,tenant_id,subject_id,binding_ref,custody_slot,
          credential_state,credential_challenge,credential_expires_at)
        values (:p,:t,:u,:b,:slot,'BINDING_AVAILABLE',:id,clock_timestamp())
        """).param("p",scope.practiceRef()).param("t",tenant).param("u",user.subjectId()).param("b",binding)
        .param("slot",scope.practiceRef().toString()).param("id",UUID.randomUUID()).update();
    db.sql("""
        insert into ouf_onboarding.api_conversation_selection(practice_id,ordinal,collection,source_id,prepare_arguments,
          prepare_key,already_bound) values (:p,0,'unit',:s,'{}',:k,true)
        """).param("p",scope.practiceRef()).param("s",id).param("k",UUID.randomUUID()).update();
    // The native profile store and its Gateway metadata read are the fixture boundary.
    db.sql("""
        insert into ouf_onboarding.api_unit_snapshot(profile_id,tenant_id,binding_ref,collection,source_id,
          profile_version,prepared_by,schema_version,fields_sha256,source_schema,unit_profile,schema_hash,
          extraction,readiness,status) values (:id,:t,:b,'unit',:s,1,:u,'v',:f,'{}','{}',:h,'{}','{}','READY')
        """).param("id",pin.profileId()).param("t",tenant).param("b",binding)
        .param("s",id).param("u",user.subjectId()).param("f","f".repeat(64)).param("h",pin.schemaHash()).update();
    db.sql("update ouf_onboarding.api_conversation_selection set profile_id=:id where practice_id=:p")
        .param("id",pin.profileId()).param("p",scope.practiceRef()).update();
    var schema = model.at("/source/schemaVersion").asText();
    when(sources.verify(pin,tenant,user.subjectId())).thenReturn(Map.of("collection","unit","binding_ref",binding,
        "source_id",id,"schema_version",schema,"fields_sha256","f".repeat(64),"extraction",Map.of()));
    var raw = JSON.createObjectNode().put("collection","unit").put("fieldsSha256","f".repeat(64)).put("schemaVersion",schema);
    ObjectNode projection = model.at("/source/projection").deepCopy();
    projection.set("document",fixture("casi-riferimento/prima").at("/input/api/documento"));
    raw.set("projection",projection);
    when(sources.schemaMetadata(eq(tenant),eq(binding),eq("unit"),anyString())).thenReturn(raw);
    var args = JSON.createObjectNode();
    args.set("unitProfileRef",model.at("/source/unitProfileRef"));
    var projected = service.project(() -> user,scope,0,args);
    var page = service.page(scope,projected,0,1,"FIELDS",false);
    JsonNode column = JSON.valueToTree(page.get("columns"));
    assertThat(column.at("/0/description").asText()).isNotBlank();
    assertThat(page).containsEntry("hasMore",true);
    model.put("analysisId",scope.analysisId().toString());
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var body = JSON.createObjectNode();
    body.set("model",model);
    body.set("manifest",fixture("catalogo"));
    assertThatThrownBy(() -> service.attest(user,scope,1,body)).isInstanceOf(SecurityException.class);
    var verified = service.attest(worker,scope,1,body);
    assertThat(service.attest(worker,scope,1,body).id()).isEqualTo(verified.id());
    assertThatThrownBy(() -> service.decide(user,scope,2,projected.configurationHash(),"confirm",""))
        .isInstanceOf(DomainFailure.class);
    Callable<String> command = () -> {
      try { return service.decide(user,scope,2,verified.configurationHash(),"confirm","").state(); }
      catch (DomainFailure stale) { return stale.code(); }
    };
    try (var pool = Executors.newFixedThreadPool(2)) {
      var outcomes = pool.invokeAll(List.of(command,command));
      var results = List.of(outcomes.getFirst().get(),outcomes.getLast().get());
      assertThat(results).contains("ATTESA_LOTTO").allMatch(s -> Set.of("ATTESA_LOTTO","ROW_STALE_VERSION").contains(s));
    }
    var approved = archive.read(tenant,scope,null);
    assertThat(approved.version()).isEqualTo(3);
    assertThat(service.read(user,scope,2).state()).isEqualTo("VERIFICATO_SU_SCHEMA");
    assertThatThrownBy(() -> archive.read("another",scope,null)).isInstanceOf(DomainFailure.class);
    var reopened = service.decide(user,scope,3,approved.configurationHash(),"changes","Verificare il significato");
    assertThat(reopened.state()).isEqualTo("CHANGES_REQUESTED");
    assertThatThrownBy(() -> service.decide(user,scope,3,approved.configurationHash(),"confirm",""))
        .isInstanceOf(DomainFailure.class);
    assertThatThrownBy(() -> db.sql("update ouf_onboarding.row_model_history set actor='other' where analysis_id=:a")
        .param("a",scope.analysisId()).update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
    verify(sources).verify(pin,tenant,user.subjectId());
    verify(sources).schemaMetadata(eq(tenant),eq(binding),eq("unit"),anyString());
  }
}
