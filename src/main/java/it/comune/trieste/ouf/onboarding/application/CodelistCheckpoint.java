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

  CodelistCheckpoint(JdbcClient db,ObjectNode context,JsonNode proposal,boolean api,String dateOrEpoch) {
    this.db=db;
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
  }

  int offset() { return offset; }

  void advance(JsonNode e,String digest,int next,String phase) {
    require(next>=offset && db.sql("""
        update ouf_onboarding.codelist_preliminary set evidence_hash=:h,evidence_ref=:ref,lot_ref=:lot,
          epoch=:epoch,next_offset=:next,checkpoint=:phase,updated_at=clock_timestamp()
        where tenant_id=:t and operation_hash=:k and fence=:v and next_offset=:offset
          and (evidence_hash is null or evidence_hash=:h)
        """).param("t",tenant).param("k",key).param("v",fence).param("offset",offset).param("next",next)
        .param("phase",phase).param("h",digest).param("ref",e.required("evidenceRef").asText())
        .param("lot",e.path("lotRef").textValue(),java.sql.Types.VARCHAR)
        .param("epoch",e.path("epoch").textValue(),java.sql.Types.VARCHAR).update()==1,"CODELIST_LOT_DRIFT");
    offset=next;
  }
}
