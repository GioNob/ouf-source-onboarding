package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CodelistRedactionTest {
  @Test void disabledSwitchCannotExposeRetainedValues() {
    Map<String,Object> cached=Map.of("status","SUCCEEDED","samples",List.of("private"),
        "columns",List.of(Map.of("name","field","distinctValues",List.of("private"),
            "distinctValuesCursor","private","distinctValuesComplete",false)));
    for (var view:List.of(ManagedMcpObservation.profile(cached,false),
        ManagedMcpObservation.preview(cached,ManagedMcpObservation.State.PROFILE_COLUMNS,
            ManagedMcpObservation.Reason.COLUMN_PAGE,false))) {
      assertFalse(view.toString().contains("private"));
      assertFalse(view.toString().contains("READ_DISTINCT_VALUES"));
      assertEquals(List.of(Map.of("name","field")),view.get("columns"));
    }
  }

  @Test void invalidatingBeforeAssessmentConsumesTheSavedReceiptRevision() {
    var projected=JSON.createObjectNode().put("revision",0).put("state","PROJECTED");
    projected.putArray("codelists").addObject();
    projected.putObject("pending").put("revision",1).putObject("plan").putArray("leaves")
        .addObject().putObject("codelist").put("contract","ouf.codelist.rule.v1");
    var invalid=RowReview.invalidate(projected);
    assertEquals(1,invalid.required("revision").asInt());
    assertFalse(invalid.has("pending"));
    assertEquals(0,projected.required("revision").asInt());
  }

  @Test void cachedAndPagedPreviewsReleaseStructureOnly() {
    var column=Map.of("name","field","distinctValues",List.of("private"),"distinctValuesCursor","private",
        "examples",List.of("private"),"distribution",Map.of("private",1),"distinctValuesComplete",false);
    var view=ManagedMcpObservation.preview(Map.of("metadata",Map.of("layers",List.of(Map.of("columns",List.of(column)))),
        "columns",List.of(column),"message","private","unknown","private","nextOffset",2),
        ManagedMcpObservation.State.PROFILE_COLUMNS,ManagedMcpObservation.Reason.COLUMN_PAGE,true);
    assertFalse(view.toString().contains("private"));
    assertFalse(view.toString().contains("READ_DISTINCT_VALUES"));
    assertEquals(2,view.get("nextOffset"));
    assertEquals(List.of(Map.of("name","field")),view.get("columns"));
  }
}
