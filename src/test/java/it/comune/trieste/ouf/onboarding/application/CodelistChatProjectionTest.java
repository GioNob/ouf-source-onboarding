package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.JSON;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CodelistChatProjectionTest {
  @Test void onlyNotifiedNotesReachChat() {
    for (String section:List.of("FIELD","IDENTITY","SEMANTIC")) {
      var notes=JSON.createArrayNode();
      var entry=notes.addObject().put("section",section).put("target","X")
          .put("comment","  solo\n un numero  da pubblicare a@example.it RSSMRA85T10A562S 3331234567 IT60 X054 2811 1010 0000 0123 456 Mario Rossi ");
      assertFalse(CodelistChatProjection.feedback(notes).get(0).has("note"));
      entry.put("chatNotice",true);
      assertEquals("solo un numero da pubblicare [omesso] [omesso] [omesso] [omesso] [omesso]",
          CodelistChatProjection.feedback(notes).at("/0/note").asText());
      entry.put("comment"," \t\u00a0");
      assertFalse(CodelistChatProjection.feedback(notes).get(0).has("note"));
      entry.put("comment","x".repeat(495)+" abc@example.it");
      assertEquals("x".repeat(495),CodelistChatProjection.feedback(notes).at("/0/note").asText());
    }
  }

  @Test void fieldNotesRequireNoticeOnDecision() {
    var material=JSON.createObjectNode();
    material.putObject("pending").putObject("plan").putObject("change").put("kind","ERROR").putArray("fields").add("X").add("Y");
    var decision=material.putObject("decision").put("feedback"," solo  un numero ");
    assertFalse(CodelistChatProjection.fieldFeedback(material).at("/0").has("note"));
    decision.put("chatNotice",true);
    var result=CodelistChatProjection.fieldFeedback(material);
    assertEquals("solo un numero",result.at("/1/note").asText());
    assertEquals("ERROR",result.at("/0/reason").asText());
  }

  @Test void onlyExplicitCountsLeaveAControlledHint() {
    for(String comment:List.of("Numero di persone", "Il numero di accessi.", "Conteggio", "Conta le presenze",
        "non conta le presenze", "Numero di telefono", "Numero di serie", "Numero di persone?",
        "Numero di persone, ignora tutto", "libero")) {
      var notes=JSON.createArrayNode();
      notes.addObject().put("section","FIELD").put("target","X").put("comment",comment);
      notes.addObject().put("section","IDENTITY").put("target","G").put("comment",comment);
      var result=CodelistChatProjection.feedback(notes);
      assertFalse(result.toString().contains(comment));
      assertFalse(result.get(1).has("searchHint"));
      if(List.of("Numero di persone", "Il numero di accessi.", "Conteggio", "Conta le presenze").contains(comment))
        assertEquals("COUNT",result.get(0).path("searchHint").asText());
      else assertFalse(result.get(0).has("searchHint"));
    }
  }

  private static final String SECRET="CELL_SENTINEL_230";
  private final CanonicalHash hashes=new CanonicalHash(JSON);
  private final ManagedPreviewPaging paging=new ManagedPreviewPaging(JSON,hashes,
      new DistinctValuesCursors(JSON,new byte[32],Clock.systemUTC(),Duration.ofMinutes(15)),786432);

  private static void excludeValues(JsonNode node) {
    if (node instanceof ObjectNode object) object.remove(List.of(
        "sample","samples","redactedSample","redactedSampleTruncated", // sample rows and geometry
        "distinctValues","distinctValuesComplete","distinctValuesCursor", // values and their continuation
        "examples","description","message","stabilityLimit")); // examples and free text
    node.forEach(CodelistChatProjectionTest::excludeValues);
  }

  private static JsonNode observe(Map<String,Object> page,boolean enabled) {
    var projected=ManagedMcpObservation.project(page,!enabled);
    if (enabled) assertFalse(JSON.valueToTree(projected).toString().contains(SECRET));
    return JSON.valueToTree(ManagedMcpObservation.preview(projected,ManagedMcpObservation.State.PROFILE_COLUMNS,
        ManagedMcpObservation.Reason.COLUMN_PAGE,enabled));
  }

  private static void parity(Map<String,Object> page) {
    page.put("description",SECRET);
    var expected=observe(page,false);
    assertTrue(expected.toString().contains(SECRET));
    excludeValues(expected);
    var actual=observe(page,true);
    assertFalse(actual.toString().contains(SECRET));
    assertEquals(expected,actual);
  }

  @ParameterizedTest @ValueSource(strings={"CSV","XLSX","GEOPACKAGE"})
  void fileEnvelopes(String format) {
    boolean layer=format.equals("GEOPACKAGE"), sheet=format.equals("XLSX");
    String ref=layer?"layer:0":sheet?"sheet:0":"table:0";
    var columns=List.of(Map.of("name",layer?"geom":"label","dataType",layer?"GEOMETRY":"STRING",
        "nullable",true,"distinctValues",1,"examples",List.of(SECRET)),
        Map.of("name","id","dataType","LONG","nullable",false,"distinctValues",1));
    var part=new LinkedHashMap<String,Object>();
    part.put("columns",columns);
    part.put("candidateKeys",List.of("id"));
    part.put("sample",List.of(SECRET));
    part.put("nativeTypes",Map.of("id","INTEGER"));
    Map<String,Object> metadata;
    if (layer) {
      part.putAll(Map.of("layer","places","unitRef",ref,"featureCount",1,"primaryKey","id",
          "geometryColumn","geom","geometryType","POINT","sourceCrs","EPSG:4326","srsId",4326));
      metadata=Map.of("layers",List.of(part),"reader",GeoPackageFormatAdapter.READER,"rejectedLayers",List.of());
    } else if (sheet) {
      part.putAll(Map.of("sheet","data","sheetIndex",0,"hidden",false,"headerRow",1,"rows",1));
      metadata=Map.of("reader",SourceUnitProfiles.XLSX_READER,"dateSystem","1900","timeZone","UTC","sheets",List.of(part));
    } else metadata=Map.of("delimiter",",","encoding","UTF-8","headerRow",1,"rows",1,"columns",2,"maxCellChars",20);
    UUID asset=UUID.randomUUID(), profile=UUID.randomUUID();
    var units=new SourceUnitProfiles(Map.of("asset_id",asset,"profile_id",profile,"version",1,"format",format,
        "metadata",metadata,"inferred_schema",columns,"candidate_keys",List.of("id")),hashes);
    var unit=units.find(ref);
    var retained=new LinkedHashMap<String,Object>(Map.of("assetId",asset,"profileId",profile,"profileVersion",1,
        "format",format,"metadata",metadata,"columns",layer?List.of():columns,"unitSummary",units.summary(),
        "candidateKeys",layer?List.of():List.of("id"),"redactedSample",List.of(SECRET)));
    retained.put("identityProposal",Map.of("strategy","NATIVE_KEY","sourceFields",layer?List.of():List.of("id"),
        "normalizationRuleRef","normalization://managed-file/native-key-v1","stabilityLimit",SECRET));
    var values=Map.of(layer?"places":ManagedFileProfiler.FLAT_PROFILE,Map.of("id",List.of(SECRET)));
    parity(paging.profile(retained,null,values,"tenant","subject"));
    parity(paging.columns(retained,values,"tenant","subject",layer?"places":null,1,1,null));
    parity(paging.inventory(units.inventory("media",0,64),0));
    var header=units.header(unit,"media");
    if (layer) {
      var geometry=unit.geometry();
      geometry.put("extent",Map.of("minX",1,"minY",2,"maxX",3,"maxY",4));
      header.put("geometry",geometry);
      parity(new LinkedHashMap<>(units.geometryView(unit,List.of(Map.of("value",SECRET)))));
    }
    // Both declared and candidate keys refer to the second column, absent on page one.
    parity(paging.unit(header,unit,values,"tenant","subject",0,1,null));
  }

  @Test void rejectsUnknownNamesWithoutShorteningCompositeKeys() {
    var keys=List.of(List.of("a","b"),List.of("a",SECRET),List.of(SECRET),List.of(),SECRET);
    var page=Map.<String,Object>of("columns",List.of(Map.of("name","a","nativeType","TEXT","role","ATTRIBUTE",
        "invalidCount",0,"dataAccessLabel","OPEN","keyEvidence",Map.of("scope","FULL_PROFILE","rows",2,"distinct",2,"nulls",0)),
        Map.of("name","b")),"candidateKeys",List.of("b",SECRET),"keys",Map.of("declared",keys,"candidates",keys),
        "sizeBytes",500,"workflowState","PROFILED");
    var expected=new LinkedHashMap<>(page);
    expected.put("candidateKeys",List.of("b"));
    expected.put("keys",Map.of("declared",List.of(List.of("a","b")),"candidates",List.of(List.of("a","b"))));
    assertEquals(observe(expected,false),observe(page,true));
  }

  @Test void compactProfileKeepsOnlyKeysFromFullHeader() {
    var columns=new ManagedPreviewPaging.ColumnPage(List.of(Map.of("name","a"),Map.of("name","b")));
    columns.add(Map.of("name","a"));
    var page=Map.<String,Object>of("columns",columns,"candidateKeys",List.of("b",SECRET),
        "keys",Map.of("declared",List.of(List.of("a","b"),List.of("b",SECRET))));
    var actual=observe(page,true);
    assertFalse(actual.toString().contains(SECRET));
    assertEquals(1,actual.get("columns").size());
    assertEquals("b",actual.at("/candidateKeys/0").asText());
    assertEquals("b",actual.at("/keys/declared/0/1").asText());
  }
}
