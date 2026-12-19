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
    context.remove(List.of("observations","lotRef","inputHash","epoch"));
    var source=JSON.createObjectNode();
    source.putObject("unitProfileRef");
    source.putArray("enum").add("ignored");
    var reply=JSON.createObjectNode();
    CodelistPractice.negotiate(reply);
    reply.set("evidence",v.get("evidence"));
    var gateway=mock(RowSemantic.class);
    when(gateway.firstLot(anyString(),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      assertEquals(Set.of("purpose","sourceId","unitProfileRef","context","proposal","extensions"),
          new HashSet<>(request.properties().stream().map(Map.Entry::getKey).toList()));
      assertEquals("PRELIMINARY_READ_ONLY",request.get("purpose").asText());
      assertFalse(request.has("enum"));
      return reply;
    });
    String epoch=v.at("/evidence/epoch").asText();
    assertEquals(v.get("evidence"),CodelistFirstLot.read(gateway,context,v.get("proposal"),source,epoch));
    assertThrows(IllegalArgumentException.class,()->CodelistFirstLot.read(gateway,context,v.get("proposal"),source,epoch+"x"));
    verify(gateway,times(2)).firstLot(anyString(),any());
    verifyNoMoreInteractions(gateway);
  }
}
