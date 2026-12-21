package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CodelistRedactionTest {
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
