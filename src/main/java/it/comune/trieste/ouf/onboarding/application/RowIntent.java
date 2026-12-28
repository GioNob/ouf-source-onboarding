package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.application.RowModelArchive.Scope;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

record RowIntent(String operation, UUID command, String batch, String digest) {
  static RowIntent original(String operation,JsonNode args) {
    return new RowIntent(operation,UUID.fromString(args.required(operation.equals("PROJECT")?"analysisId":"commandKey").asText()),
        args.required("batchId").asText(),hash(JSON.createArrayNode().add(operation).add(args)));
  }

  static RowIntent query(JsonNode args) {
    var op=args.required("operation").asText();
    require(Set.of("PROJECT","PROPOSE").contains(op) && args.path("batchId").asText().matches("[a-f0-9]{64}")
        && args.path("requestHash").asText().matches("sha256:[a-f0-9]{64}")
        && (!op.equals("PROJECT") || args.get("analysisId").equals(args.get("commandKey"))),"ROW_ARGUMENTS");
    return new RowIntent(op,UUID.fromString(args.required("commandKey").asText()),args.get("batchId").asText(),
        args.get("requestHash").asText());
  }

  private static final String WHERE="""
      tenant_id=:tenant and issuer=:issuer and subject_id=:subject and batch_id=:batch
      and operation=:op and command_key=:key
      """;

  private JdbcClient.StatementSpec bind(JdbcClient db,String sql,PrincipalContext p) {
    return db.sql(sql).param("tenant",p.tenantId()).param("issuer",p.issuer()).param("subject",p.subjectId())
        .param("batch",batch).param("op",operation).param("key",command);
  }

  record Stored(Scope scope,String hash,UUID event,String rejection) {}

  Optional<Stored> lookup(JdbcClient db,PrincipalContext p,UUID analysis) {
    return bind(db,"select * from ouf_onboarding.row_model_intent where "+WHERE,p).query((r,i) ->
        new Stored(new Scope(r.getObject("practice_id",UUID.class),r.getObject("analysis_id",UUID.class)),
            r.getString("request_hash"),r.getObject("event_id",UUID.class),r.getString("rejection"))).optional()
        .map(row -> {
          if (!digest.equals(row.hash) || !row.scope.analysisId().equals(analysis)) throw conflict();
          return row;
        });
  }

  private static RuntimeException conflict() {
    return SourceApiService.failure(HttpStatus.CONFLICT,"IDEMPOTENCY_KEY_REUSE",false);
  }

  void reserve(JdbcClient db,PrincipalContext p,Scope scope) {
    bind(db,"""
        insert into ouf_onboarding.row_model_intent
          (tenant_id,issuer,subject_id,batch_id,operation,command_key,analysis_id,practice_id,request_hash)
        values (:tenant,:issuer,:subject,:batch,:op,:key,:a,:p,:h) on conflict do nothing
        """,p).param("a",scope.analysisId()).param("p",scope.practiceRef()).param("h",digest).update();
    var prior=lookup(db,p,scope.analysisId()).orElseThrow(RowModelArchive::stale);
    if (!scope.equals(prior.scope) || prior.rejection!=null) throw conflict();
  }

  void reject(JdbcClient db,PrincipalContext p,String code) {
    bind(db,"update ouf_onboarding.row_model_intent set rejection=:code where "+WHERE+
        " and request_hash=:h and rejection is null and event_id is null",p)
        .param("code",code).param("h",digest).update();
  }

  void committed(JdbcClient db,PrincipalContext p,UUID event) {
    if (bind(db,"update ouf_onboarding.row_model_intent set event_id=:e where "+WHERE+
        " and request_hash=:h and rejection is null and event_id is null",p)
        .param("e",event).param("h",digest).update()!=1) throw conflict();
  }
}
