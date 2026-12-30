package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class MeaningMetadataTest {
  final ObjectNode expected,model=JSON.createObjectNode(),config=JSON.createObjectNode(),verified=JSON.createObjectNode();
  final ObjectNode column,property;
  final String id="00000000-0000-4000-8000-000000000030";
  final String batch="ab".repeat(32),publication="00000000-0000-4000-8000-000000000031";
  final String practice;

  MeaningMetadataTest() throws Exception {
    expected=parse(getClass().getResourceAsStream("/d245/d-meaning-metadata.json").readAllBytes());
    practice=expected.get("practiceRef").asText();
    model.put("contract","ouf.row-model.v2").put("revision",1);
    var source=model.putObject("source").put("mode","CSV");
    var projection=source.putObject("projection").put("delimiter",",").put("quote","\"");
    projection.putArray("header").add("private").add("raw");
    var plan=model.putObject("plan");
    plan.putObject("roots").put("record","urn:class");
    column=plan.putArray("leaves").addObject().put("action","INCLUDE").put("field","raw")
        .put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON).put("policyRef",RowV2.CSV_POLICY);
    column.putObject("target").put("role","PROPERTY").put("propertyIri","urn:property");
    model.putObject("catalog").put("publicationSetId",publication);
    var bindings=config.putArray("semanticReferenceBindings");
    for(String kind:List.of("PROPERTY","CLASS")) {
      String iri="urn:"+kind.toLowerCase(Locale.ROOT);
      var term=bindings.addObject().put("semanticId",iri).put("artifactType",kind)
          .put("publicationSetId",publication).put("revisionId",UUID.randomUUID().toString());
      verified.set(iri,term.deepCopy().put("labelIt",kind.equals("PROPERTY")?"colore":"oggetto"));
    }
    property=(ObjectNode)verified.get("urn:property");
  }

  private ObjectNode project(String cell) {
    var bytes=("private,raw\r\n"+cell+",alfa\r\n").getBytes(StandardCharsets.UTF_8);
    model.withObject("/source/observed").put("fileHash",RowCsv.digest(bytes));
    return MeaningMetadata.document(expected,model,config,MeaningMetadata.labels(model,verified),1,false,()->bytes);
  }

  @Test void ownerDocumentAndCanonicalHashMatchIncludingAfterIdenticalReplay() {
    var result=project("beta");
    assertEquals(expected,result);
    assertEquals(result,project("beta"));
    assertEquals(expected.get("evidenceHash").asText(),hash(result.deepCopy().without("evidenceHash")));
    var query=MeaningMetadata.Query.parseRequest(expected.deepCopy().retain("practiceRef","revision","ordinal","evidenceHash"),true);
    assertEquals(expected,query.checked(result));
    property.put("labelIt","altro");
    assertThrows(DomainFailure.class,()->query.checked(project("beta")));
    property.put("revisionId",practice);
    assertThrows(DomainFailure.class,()->project("beta"));
  }

  @Test void absentRestrictedAndUnverifiedNeverUseTheHeadingOrTheChatProposal() {
    column.remove("dataAccessLabel");
    assertEquals(MeaningMetadata.local("PROFILE_CLASSIFICATION_PENDING"),project("beta"));
    column.put("dataAccessLabel","RESTRICTED");
    assertEquals(MeaningMetadata.local("COLUMN_RESTRICTED"),project("beta"));
    column.put("dataAccessLabel","OPEN").put("label","suggerimento");
    verified.remove("urn:property");
    assertEquals(MeaningMetadata.local("NO_VERIFIED_MEANING"),project("beta"));
  }

  @Test void compatibilityAccentsComponentsOtherColumnsAndDescriptionsArePrivate() {
    var unsafe=MeaningMetadata.local("UNSAFE_MEANING_TERMS");
    for(String value:List.of("colore","CoLoRé","cＯlore","oggeTTo","voce colore")) assertEquals(unsafe,project(value));
    property.put("descriptionIt","Cólore");
    assertEquals(unsafe,project("beta"));
    property.remove("descriptionIt");
    for(String value:List.of("a","uno_due_tre_quattro","testo libero","codice123","urn:tipo","a".repeat(33))) {
      property.put("labelIt",value);
      assertEquals(unsafe,project("beta"));
    }
    property.put("labelIt","data_inizio");
    assertEquals(unsafe,project("INIZIO"));
    assertEquals("data_inizio",project("beta").at("/meaningTerms/0").asText());
    property.put("labelIt","caffe\u0300");
    assertEquals("caffè",project("beta").at("/meaningTerms/0").asText());
    assertEquals(unsafe,project("CAFFE"));
    property.put("labelIt","x".repeat(32));
    var type=(ObjectNode)verified.get("urn:class");
    type.put("labelIt","y".repeat(17));
    assertEquals(unsafe,project("beta"));
    type.put("labelIt","y".repeat(16));
    assertTrue(project("beta").has("evidenceHash"));
    verified.remove("urn:class");
    var without=project("beta");
    assertTrue(without.path("classField").isNull() && without.path("classTerms").isEmpty());
  }

  @Test void aHumanSelectionStillUsesOnlyTheBoundLabelAndTheOriginalBytes() {
    project("beta");
    var bytes="private,raw\r\nbeta,alfa\r\n".getBytes(StandardCharsets.UTF_8);
    var approved=MeaningMetadata.document(expected,model,config,MeaningMetadata.labels(model,verified),1,true,()->bytes);
    assertEquals("APPROVED_COLUMN_TERM",approved.path("field").asText());
    assertEquals(expected.get("meaningTerms"),approved.get("meaningTerms"));
    assertNotEquals(expected.get("evidenceHash"),approved.get("evidenceHash"));
    bytes[0]++;
    assertThrows(DomainFailure.class,()->MeaningMetadata.document(expected,model,config,
        MeaningMetadata.labels(model,verified),1,true,()->bytes));
  }

  @Test void selectorsAreClosedAndMatchExactly() {
    var read=expected.deepCopy().retain("practiceRef","revision","ordinal","unitProfileRef")
        .put("contract","ouf.row-model.v2").put("view",MeaningMetadata.VIEW).put("batchId",batch).put("analysisId",id);
    var verify=expected.deepCopy().retain("practiceRef","revision","ordinal","evidenceHash");
    for(var body:List.of(read,verify)) {
      boolean check=body==verify;
      for(var entry:body.properties()) {
        assertThrows(IllegalArgumentException.class,()->MeaningMetadata.Query.parseRequest(body.deepCopy().without(entry.getKey()),check));
        assertThrows(IllegalArgumentException.class,()->MeaningMetadata.Query.parseRequest(body.deepCopy().putNull(entry.getKey()),check));
      }
      for(var bad:List.of(body.deepCopy().put("ordinal",-1),body.deepCopy().put("ordinal",512),
          body.deepCopy().put("ordinal","1"),body.deepCopy().put("revision",0),body.deepCopy().put("revision",2147483648L),
          body.deepCopy().put("revision",1.0),body.deepCopy().put("practiceRef","invalid"),body.deepCopy().put("tenant","other")))
        assertThrows(IllegalArgumentException.class,()->MeaningMetadata.Query.parseRequest(bad,check));
      for(int ordinal:List.of(0,511)) MeaningMetadata.Query.parseRequest(body.deepCopy().put("ordinal",ordinal),check);
      for(String raw:List.of("{\"ordinal\":1,"+body.toString().substring(1),body+"{}", "\ufeff"+body))
        assertThrows(IllegalArgumentException.class,()->parse(raw.getBytes(StandardCharsets.UTF_8)));
    }
    assertThrows(IllegalArgumentException.class,()->MeaningMetadata.Query.parseRequest(verify.put("evidenceHash","wrong"),true));
    for(String wrong:List.of(id,"ab".repeat(31),"AB".repeat(32)))
      assertThrows(IllegalArgumentException.class,()->MeaningMetadata.Query.parseRequest(read.deepCopy().put("batchId",wrong),false));
    var query=MeaningMetadata.Query.parseRequest(read,false);
    var analysis=UUID.fromString(id);
    var unit=read.get("unitProfileRef");
    query.matches(1,analysis,batch,unit);
    assertThrows(DomainFailure.class,()->query.matches(2,analysis,batch,unit));
    assertThrows(DomainFailure.class,()->query.matches(1,analysis,"0".repeat(64),unit));
    assertThrows(DomainFailure.class,()->query.matches(1,UUID.randomUUID(),batch,unit));
    assertThrows(DomainFailure.class,()->query.matches(1,analysis,batch,JSON.createObjectNode()));
  }
}
