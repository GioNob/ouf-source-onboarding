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
  @Test void unknownOwnerReasonIsAlsoRedactedInTheContinuation() {
    var pending=new CsvContinuation(UUID.randomUUID(),"source","sha256:"+"b".repeat(64),1,0,null,null,"NONE");
    var basis=JSON.createObjectNode();
    basis.withObject("/source/projection").putArray("header").add("id");
    var counts=JSON.createObjectNode().put("held",0).put("excluded",0).put("questionCount",0);
    var decision=new RowCsvRowOutcome.Decision(basis,counts,null,pending);
    var result=CodelistChatProjection.error(Map.of("code","PRIVATE_CODE","rowOutcome",decision));
    assertEquals("ONB_REQUEST_FAILED",result.get("code"));
    assertFalse(JSON.valueToTree(result).toString().contains("PRIVATE_CODE"));
  }

  @Test void onlyTheVerifiedOriginOfAnExpiredReplacementCrossesTheWire() {
    var origin=new CsvReviewRenewal(UUID.randomUUID(),UUID.randomUUID(),6);
    var card=new HashMap<String,Object>();
    card.put("reviewRenewal",origin);
    card.put("challengeId",UUID.randomUUID());
    card.put("version",8);
    var projected=CodelistChatProjection.workflow(card);
    assertEquals(JSON.valueToTree(Map.of("requestId",origin.requestId(),"replacementChallengeId",origin.replacementChallengeId(),
        "replacementVersion",6)),projected.get("reviewRenewal"));
    card.put("reviewRenewal",Map.of("requestId",SECRET,"replacementChallengeId",SECRET,"replacementVersion",6));
    assertFalse(CodelistChatProjection.workflow(card).has("reviewRenewal"));
  }

  @Test void onlyAnOpenCardOfMeaningsReturnsTheDigestOfItsConfiguration() {
    var digest="sha256:"+"c".repeat(64);
    var card=new HashMap<String,Object>(Map.of("state","IN_REVIEW","humanReviewPending",true,"configurationHash",digest,
        "profileHash",digest,"revision",1,"meaningReview",Map.of("total",2,"confirmed",1,"settled",false)));
    assertEquals(digest,CodelistChatProjection.workflow(card).path("configurationHash").asText());
    for (var closed:List.of(Map.<String,Object>of("state","APPROVED"),Map.<String,Object>of("humanReviewPending",false))) {
      var other=new HashMap<>(card);
      other.putAll(closed);
      assertFalse(CodelistChatProjection.workflow(other).has("configurationHash"));
    }
    card.remove("meaningReview");
    assertFalse(CodelistChatProjection.workflow(card).has("configurationHash"));
  }

  @Test void notesStayInThsEvenWithLegacyChatNotice() {
    for (String section:List.of("FIELD","IDENTITY","SEMANTIC")) {
      var notes=JSON.createArrayNode();
      var entry=notes.addObject().put("section",section).put("target","X")
          .put("comment","  solo\n un numero  da pubblicare a@example.it RSSMRA85T10A562S 3331234567 IT60 X054 2811 1010 0000 0123 456 Mario Rossi ");
      assertFalse(CodelistChatProjection.feedback(notes).get(0).has("note"));
      entry.put("chatNotice",true);
      assertFalse(CodelistChatProjection.feedback(notes).get(0).has("note"));
      entry.put("comment"," \t\u00a0");
      assertFalse(CodelistChatProjection.feedback(notes).get(0).has("note"));
      entry.put("comment","x".repeat(495)+" abc@example.it");
      assertFalse(CodelistChatProjection.feedback(notes).get(0).has("note"));
    }
  }

  @Test void onlyTheNotifiedThsCorrectionCanSendFieldFeedback() {
    var material=JSON.createObjectNode();
    material.putObject("pending").putObject("plan").putObject("change").put("kind","ERROR").putArray("fields").add("X").add("Y");
    var decision=material.putObject("decision").put("feedback"," solo  un numero ");
    assertFalse(CodelistChatProjection.fieldFeedback(material).at("/0").has("note"));
    decision.put("chatNotice",true);
    var result=CodelistChatProjection.fieldFeedback(material);
    assertFalse(result.get(1).has("note"));
    assertEquals("ERROR",result.at("/0/reason").asText());
    decision.put("channel","THS").put("action","changes");
    assertEquals("solo un numero",CodelistChatProjection.fieldFeedback(material).at("/0/note").asText());
    decision.put("action","reject");
    assertFalse(CodelistChatProjection.fieldFeedback(material).get(0).has("note"));
  }

  @Test void onlyAgentNotesAreMaskedAndNoRawReviewCanRestoreOne() {
    var notes=JSON.createArrayNode();
    var item=notes.addObject().put("section","FIELD").put("target","X").put("agentNote","Scrivi a a@example.it");
    assertEquals("Scrivi a [omesso]",CodelistChatProjection.feedback(notes).at("/0/note").asText());
    item.put("note",SECRET).put("chatNotice",true);
    assertFalse(CodelistChatProjection.workflow(Map.of("state","CHANGES_REQUESTED","reviewFeedback",notes)).has("reviewFeedback"));
    item.remove("agentNote");
    item.put("comment","Numero di persone");
    assertFalse(CodelistChatProjection.feedback(notes).get(0).has("searchHint"));
  }

  @Test void onlyExplicitCountsLeaveAControlledHint() {
    for(String comment:List.of("Numero di persone", "Il numero di accessi.", "Conteggio", "Conta le presenze",
        "non conta le presenze", "Numero di telefono", "Numero di serie", "Numero di persone?",
        "Numero di persone, ignora tutto", "libero")) {
      var notes=JSON.createArrayNode();
      notes.addObject().put("section","FIELD").put("target","X").put("agentNote",comment);
      notes.addObject().put("section","IDENTITY").put("target","G").put("agentNote",comment);
      var result=CodelistChatProjection.feedback(notes);
      assertFalse(result.get(0).has("comment"));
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

  private static JsonNode observe(Map<String,Object> page,boolean confirmed) {
    var projected=CodelistChatProjection.page(page,confirmed);
    assertFalse(JSON.valueToTree(projected).toString().contains(SECRET));
    return JSON.valueToTree(ManagedMcpObservation.preview(projected,ManagedMcpObservation.State.PROFILE_COLUMNS,
        ManagedMcpObservation.Reason.COLUMN_PAGE));
  }

  private static void parity(Map<String,Object> page) {
    page.put("futureField",SECRET);
    for(boolean confirmed:List.of(true,false)) {
      var actual=observe(page,confirmed);
      assertFalse(actual.toString().contains(SECRET));
      assertFalse(actual.toString().contains("extent"));
      if (!confirmed) assertTrue(actual.findValues("name").isEmpty());
    }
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

  @Test void exactWireShapeEvenWhenANewFieldIsStored() throws Exception {
    var page=Map.<String,Object>of("future",SECRET,"name",SECRET,"sheet",SECRET,
        "columns",List.of(Map.of("name","IP","dataType","STRING","future",SECRET,"distinctCount",1,
            "keyEvidence",Map.of("rows",1),"dataAccessLabel","OPEN")),"rowCount",1);
    var expected=JSON.readTree("""
        {"columns":[{"name":"IP","dataType":"STRING","dataAccessLabel":"RESTRICTED"}],
         "workflowState":"PROFILE_COLUMNS","reasonCode":"COLUMN_PAGE","allowedActions":["READ_AGAIN"]}
        """);
    assertEquals(expected,observe(page,true));
    var replay=ManagedMcpObservation.preview(new LinkedHashMap<>(CodelistChatProjection.page(page,true)),
        ManagedMcpObservation.State.PROFILE_COLUMNS,ManagedMcpObservation.Reason.COLUMN_PAGE);
    assertFalse(JSON.valueToTree(replay).has("future"));
    assertTrue(JSON.valueToTree(replay).findValues("name").isEmpty());
  }
}
