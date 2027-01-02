package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class OpenDataObjectsTest {
  final ObjectNode page,journal=JSON.createObjectNode();
  final String base="https://p.invalid/opendata";
  final ObjectNode column;
  OpenDataObjectsTest() throws Exception {
    page=parse(getClass().getResourceAsStream("/d245/c-preview.json").readAllBytes());
    journal.put("objectBase",base).set("draftHash",page.get("draftHash"));
    column=journal.putObject("rule").put("name","nuovo").putArray("columns").addObject().put("header","etichetta");
  }

  private ObjectNode validate(ObjectNode candidate,String part) {
    return OpenDataObjects.validate(journal,candidate,part,NullNode.instance);
  }

  private void changed(ObjectNode candidate) {
    var error=assertThrows(DomainFailure.class,()->validate(candidate,"FILE"));
    assertEquals(412,error.status().value());
    assertEquals("OPEN_DATA_DRAFT_CHANGED",error.code());
  }

  @Test void publicBytesAndDigestMatchAndTheAddressSurvivesRenaming() throws Exception {
    var result=validate(page,"FILE");
    var csv=new StringJoiner(",","","\r\n");
    result.get("header").forEach(h->csv.add(h.textValue()));
    var row=new StringJoiner(",","","\r\n").add(result.at("/items/0/id").textValue());
    result.at("/items/0/values").forEach(v->row.add(v.textValue()));
    var bytes=(csv.toString()+row).getBytes(StandardCharsets.UTF_8);
    assertArrayEquals(getClass().getResourceAsStream("/d245/c-object.csv").readAllBytes(),bytes);
    assertEquals("sha256:079d425012310836cd00a8888436496a8feffe230788552ab97a0637abbdba6c",RowCsv.digest(bytes));
    assertTrue(OpenDataObjects.seen(journal,result,"FILE",NullNode.instance));
    journal.withObject("/rule").put("name","rinominato");
    assertEquals(page,validate(page.deepCopy(),"FILE"));
    var url=page.at("/items/0/values/0").asText();
    for(var replacement:List.of(url+"?a",url.replace("gruppo-a","rinominato"),url.replace("https","http"),
        url.replace("gruppo-a","ente"),url.replace("0010","0020"),url.replace("/oggetti/","/%2f/"),"")) {
      var copy=page.deepCopy();
      copy.withArray("/items/0/values").set(0,TextNode.valueOf(replacement));
      changed(copy);
    }
    journal.put("objectBase","https://changed.invalid/opendata");
    changed(page);
    OpenDataDelivery.forget(journal);
    assertFalse(journal.has("objectFirst") || journal.has("objectSlug"));
  }

  @Test void controlledTriplesStayInOrderAndExcludedRowsHaveNoAddress() {
    var digest=page.at("/items/0/valueHash");
    column.putObject("term").put("vocabularyRef","urn:list");
    changed(page);
    page.withArray("header").add("etichetta_uri").add("etichetta_fino_al");
    page.withArray("/items/0/values").add("urn:item").add("");
    assertEquals(digest,validate(page,"FILE").at("/items/0/valueHash"));
    for(String part:List.of("OUT","HELD")) assertThrows(DomainFailure.class,()->validate(page,part));
    page.withArray("/items/0/values").set(0,TextNode.valueOf(""));
    for(String part:List.of("OUT","HELD")) validate(page,part);
    page.withObject("/items/0").putNull("valueHash");
    validate(page,"OUT");
    assertThrows(DomainFailure.class,()->validate(page,"HELD"));
    changed(page);
  }

  @Test void firstSlugIsThePreparedNameAndChangedDependenciesInvalidateThePage() {
    journal.putObject("state").put("number",0);
    changed(page);
    journal.withObject("/rule").put("name","gruppo-a");
    assertEquals(page,validate(page,"FILE"));
    journal.put("draftHash",hash(page));
    changed(page);
  }

  @Test void invalidPagesAndEmptyFragmentsCannotAuthorizePublication() {
    for(var entry:page.properties()) changed(page.deepCopy().without(entry.getKey()));
    changed(page.deepCopy().put("extra",1));
    changed(page.deepCopy().put("partial",true));
    changed(page.deepCopy().put("partial",1));
    changed(page.deepCopy().put("nextCursor","x".repeat(4097)));
    changed(page.deepCopy().put("draftHash",hash(page)));
    var copy=page.deepCopy();
    copy.withObject("/items/0").put("id","bad");
    changed(copy);
    copy=page.deepCopy();
    copy.withObject("/items/0").put("extra",true);
    changed(copy);
    copy=page.deepCopy();
    for(int i=0;i<50;i++) copy.withArray("items").add(page.at("/items/0"));
    changed(copy);
    copy=page.deepCopy().put("nextCursor","continue").put("partial",true);
    copy.putArray("items");
    assertFalse(OpenDataObjects.seen(journal,validate(copy,"FILE"),"FILE",NullNode.instance));
    assertFalse(OpenDataObjects.seen(journal,page,"FILE",TextNode.valueOf("other")));
    assertTrue(OpenDataObjects.seen(journal,page,"FILE",copy.get("nextCursor")));
    column.put("header","object_url");
    var error=assertThrows(DomainFailure.class,()->validate(page,"FILE"));
    assertEquals(422,error.status().value());
    assertEquals("OPEN_DATA_RESERVED_HEADER",error.code());
  }
}
