package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class CodelistFirstLotTest {
  @Test void reservedReadIsBoundToEpochAndNeverUsesEnumOrAnExecutionGrant() throws Exception {
    var v=CodelistPracticeTest.vector("11-api-first-lot");
    ObjectNode context=v.get("evidence").deepCopy();
    context.remove(List.of("observations","lotRef","inputHash","epoch","evidenceRef","basis"));
    var source=JSON.createObjectNode();
    source.putObject("unitProfileRef").put("profileId",UUID.randomUUID().toString());
    source.put("schemaVersion","v1");
    var profile=JSON.createObjectNode().put("eligibleFrom","2026-01-01T00:00:00Z");
    CodelistPractice.negotiate(profile);
    var api=new CodelistFirstLot.Authority("a".repeat(64),profile,JSON.createObjectNode(),context.get("generation"),
        "unit","f".repeat(64),java.time.Instant.now().plusSeconds(600),UUID.randomUUID(),1);
    var checkpoint=mock(CodelistCheckpoint.class);
    source.putArray("enum").add("ignored");
    var reply=JSON.createObjectNode();
    CodelistPractice.negotiate(reply);
    reply.set("evidence",v.get("evidence"));
    var gateway=mock(RowSemantic.class);
    when(gateway.firstLot(anyString(),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      assertFalse(request.has("context"));
      for (String k:List.of("tenant","generation","lotRef","evidenceRef","epoch","fieldsSha256","schemaVersion","collection"))
        assertTrue(request.hasNonNull(k),k);
      var evidence=(ObjectNode)reply.get("evidence");
      for (String k:List.of("lotRef","evidenceRef")) evidence.set(k,request.get(k));
      reply.put("requestHash",hash(request));
      assertEquals("PRELIMINARY_READ_ONLY",request.get("purpose").asText());
      assertFalse(request.has("enum"));
      return reply;
    });
    String epoch=v.at("/evidence/epoch").asText();
    assertEquals(v.get("evidence"),CodelistFirstLot.read(gateway,context,v.get("proposal"),source,epoch,checkpoint,api));
    assertThrows(IllegalArgumentException.class,()->CodelistFirstLot.read(gateway,context,v.get("proposal"),source,epoch+"x",checkpoint,api));
    verify(gateway,times(2)).firstLot(anyString(),any());
    verifyNoMoreInteractions(gateway);
  }
}
