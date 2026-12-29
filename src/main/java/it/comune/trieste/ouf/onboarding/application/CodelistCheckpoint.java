package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Short CAS writes around the protected reads. Never holds a transaction across calls. */
final class CodelistCheckpoint {
  private final JdbcClient db;
  private final String tenant,key;
  private final long fence;
  private int offset;
  private boolean earlier;
  private final JsonNode proposal;
  private final int pin;

  CodelistCheckpoint(JdbcClient db,ObjectNode context,JsonNode proposal,boolean api,String dateOrEpoch) {
    this.db=db;
    this.proposal=proposal;
    pin=context.required("pinVersion").asInt();
    tenant=context.required("tenant").asText();
    key=hash(JSON.createArrayNode().add(context).add(proposal).add(dateOrEpoch));
    var row=db.sql("""
        insert into ouf_onboarding.codelist_preliminary as p
          (tenant_id,operation_hash,practice_id,analysis_id,revision,field_name,basis,checkpoint)
        values(:t,:k,:p,:a,:r,:field,:basis,'EVIDENCE_PENDING')
        on conflict(tenant_id,operation_hash) do update set fence=p.fence+1,updated_at=clock_timestamp()
        returning fence,next_offset
        """).param("t",tenant).param("k",key).param("p",UUID.fromString(context.get("practiceRef").asText()))
        .param("a",UUID.fromString(context.get("analysisId").asText())).param("r",context.get("revision").asInt())
        .param("field",context.get("field").asText()).param("basis",api?"FIRST_API_LOT":"CSV_FILE")
        .query().singleRow();
    fence=(long)row.get("fence");
    offset=(int)row.get("next_offset");
    earlier=offset>0;
  }

  static String attestation(JsonNode proposal,String digest) {
    var binding=JSON.createObjectNode().put("evidenceHash",digest);
    if (CodelistCsvV2.proposalContract(proposal)) {
      binding.set("proposal",proposal);
      return hash(binding);
    }
    for (String k:List.of("node","field","dependsOn","validity")) binding.set(k,proposal.required(k));
    if (proposal.path("match").has("descriptionField"))
      binding.set("descriptionField",proposal.at("/match/descriptionField"));
    return hash(binding);
  }

  static ObjectNode attestations(JdbcClient db,ObjectNode pin,Set<UUID> analyses) {
    pin.remove("observedDate");
    pin.put("practiceState","DRAFT");
    List<String> hashes=analyses.isEmpty() ? List.of() : db.sql("""
        select distinct attestation from ouf_onboarding.codelist_preliminary
        where tenant_id=:t and practice_id=:p and verification_pin=:v and attestation is not null
          and basis='CSV_FILE' and analysis_id in (:analyses) and checkpoint in ('VERIFYING','VERIFIED') order by attestation limit 4097
        """).param("t",pin.required("tenant").asText()).param("p",UUID.fromString(pin.required("practiceRef").asText()))
        .param("analyses",analyses).param("v",pin.required("version").asInt()).query(String.class).list();
    require(hashes.size()<=4096,"ROW_SIZE");
    pin.set("evidenceHashes",JSON.valueToTree(hashes));
    return pin;
  }

  ObjectNode reserve(ObjectNode request,ObjectNode technical,CodelistFirstLot.Authority authority) {
    var expires=authority.expires();
    request.put("operationId",key).put("expiresAt",expires.toString());
    require(db.sql("""
        update ouf_onboarding.codelist_preliminary set mandate_hash=:h,api_pin=:pin,api_batch=:b,api_profile_hash=:profile,
          profile_id=:id,expires_at=:expires,
          api_mandate_ref=case when mandate_hash is null then :ref else api_mandate_ref end,
          api_mandate_generation=case when mandate_hash is null then :generation else api_mandate_generation end
        where tenant_id=:t and operation_hash=:k and fence=:v and basis='FIRST_API_LOT'
          and (mandate_hash is null or (mandate_hash=:h and api_pin=:pin and api_batch=:b and api_profile_hash=:profile
            and expires_at=:expires and (api_mandate_ref is null or
              (api_mandate_ref=:ref and api_mandate_generation=:generation))))
          and clock_timestamp()<:expires
        """).param("h",hash(request)).param("pin",canonical(technical)).param("b",authority.batch()).param("profile",hash(authority.profile()))
        .param("ref",authority.mandateRef()).param("generation",authority.mandateGeneration())
        .param("id",UUID.fromString(technical.at("/unitProfileRef/profileId").asText()))
        .param("expires",java.sql.Timestamp.from(expires)).param("t",tenant).param("k",key).param("v",fence)
        .update()==1,"CODELIST_MANDATE");
    return request;
  }

  int offset() { return offset; }

  /**
   * Pages confirmed in an earlier attempt are only a memory: Semantic keeps them for a limited time. When it refuses what
   * follows them, the same evidence is sent again from its first page, once in each attempt.
   * @return false if this attempt has itself sent every page: the refusal has another cause
   */
  boolean again() {
    if (!earlier) return false;
    require(db.sql("""
        update ouf_onboarding.codelist_preliminary set next_offset=0,updated_at=clock_timestamp()
        where tenant_id=:t and operation_hash=:k and fence=:v and next_offset=:offset
        """).param("t",tenant).param("k",key).param("v",fence).param("offset",offset).update()==1,"CODELIST_LOT_DRIFT");
    earlier=false;
    offset=0;
    return true;
  }

  void advance(JsonNode e,String digest,int next,String phase) {
    require(next>=offset && db.sql("""
        update ouf_onboarding.codelist_preliminary set verification_pin=:pin,attestation=:a,evidence_hash=:h,evidence_ref=:ref,lot_ref=:lot,
          epoch=:epoch,next_offset=:next,checkpoint=:phase,updated_at=clock_timestamp()
        where tenant_id=:t and operation_hash=:k and fence=:v and next_offset=:offset
          and (evidence_hash is null or evidence_hash=:h)
        """).param("t",tenant).param("k",key).param("v",fence).param("offset",offset).param("next",next)
        .param("pin",pin).param("a",attestation(proposal,digest)).param("phase",phase).param("h",digest).param("ref",(e.has("context")?e.required("context"):e).required("evidenceRef").asText())
        .param("lot",e.path("lotRef").textValue(),java.sql.Types.VARCHAR)
        .param("epoch",e.path("epoch").textValue(),java.sql.Types.VARCHAR).update()==1,"CODELIST_LOT_DRIFT");
    offset=next;
  }
}
