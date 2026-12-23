package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Runs in the native revision/decision transaction. */
final class CodelistReview {
  static void save(JdbcClient db,JsonNode model,JsonNode receipts,int version) {
    var leaves=RowModel.index(model.at("/plan/leaves"),"field");
    for (var r:receipts) {
      var candidate=leaves.get(r.required("field").asText()).required("codelist");
      CodelistPractice.requireLegacy(r);
      CodelistPractice.requireLegacy(candidate);
      require(hash(r).equals(candidate.at("/verification/receiptHash").asText()),"CODELIST_PIN");
      db.sql("""
          insert into ouf_onboarding.codelist_practice(tenant_id,practice_id,analysis_id,revision,field_name,
            expected_version,profile,checkpoint,evidence_ref,evidence_hash,receipt_hash,receipt,candidate)
          values(:t,:p,:a,:r,:f,:v,'ouf.codelist.v1',:s,:e,:h,:rh,:receipt,:candidate)
          """).param("t",r.get("tenant").asText()).param("p",UUID.fromString(r.get("practiceRef").asText()))
          .param("a",UUID.fromString(r.get("analysisId").asText())).param("r",r.get("revision").asInt())
          .param("f",r.get("field").asText()).param("v",version).param("s",r.get("status").asText())
          .param("e",r.get("evidenceRef").asText()).param("h",r.get("evidenceHash").asText())
          .param("rh",hash(r)).param("receipt",canonical(r)).param("candidate",canonical(candidate)).update();
    }
  }

  static ArrayNode summaries(JdbcClient db,UUID practice,JsonNode model) {
    var result=JSON.createArrayNode();
    if (!CodelistPractice.present(model)) return result;
    for (var leaf:model.at("/plan/leaves")) if (CodelistPractice.verified(leaf)) {
      var receipt=db.sql("""
          select receipt from ouf_onboarding.codelist_practice
          where tenant_id=:t and practice_id=:p and analysis_id=:a and revision=:r and field_name=:f
            and receipt_hash=:h and candidate=:c
          """).param("t",model.get("tenant").asText()).param("p",practice)
          .param("a",UUID.fromString(model.get("analysisId").asText())).param("r",model.get("revision").asInt())
          .param("f",leaf.get("field").asText()).param("h",leaf.at("/codelist/verification/receiptHash").asText())
          .param("c",canonical(leaf.get("codelist"))).query(String.class).single();
      var r=parse(receipt.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      require(hash(r).equals(leaf.at("/codelist/verification/receiptHash").asText()),"CODELIST_PIN");
      result.add(CodelistEvidence.summary(r));
    }
    return result;
  }

  static void approve(JdbcClient db,UUID practice,JsonNode model,UUID decision,int version) {
    for (var leaf:model.at("/plan/leaves")) if (CodelistPractice.verified(leaf)) {
      require(db.sql("""
          update ouf_onboarding.codelist_practice set checkpoint='APPROVED',decision_id=:id,
            approved_rule=candidate,expected_version=:next
          where tenant_id=:t and practice_id=:p and analysis_id=:a and revision=:r and field_name=:f
            and expected_version<=:v and decision_id is null and candidate=:c and receipt_hash=:h
          """).param("t",model.get("tenant").asText()).param("p",practice).param("id",decision)
          .param("a",UUID.fromString(model.get("analysisId").asText())).param("r",model.get("revision").asInt())
          .param("f",leaf.get("field").asText()).param("h",leaf.at("/codelist/verification/receiptHash").asText())
          .param("c",canonical(leaf.get("codelist"))).param("v",version).param("next",version+1).update()==1,"STALE_APPROVAL");
    }
  }
}
