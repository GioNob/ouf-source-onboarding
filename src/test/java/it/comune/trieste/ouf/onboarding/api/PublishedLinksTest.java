package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.application.RowCsvPractice;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class PublishedLinksTest {
  private static final int LIMIT=4*1024*1024;
  private static final String A="urn:x:a", B="urn:x:b";
  private final ObjectMapper json=new ObjectMapper();
  private final RowCsvPractice.Published saved=new RowCsvPractice.Published("saved","kind","pub","File",Map.of("p","P"),
      json.createObjectNode(),List.of(),Map.of("record",Map.of("p","P","q","Q"),"detail",Map.of("p","D")));

  private ObjectNode property(String node,String iri,Object value) {
    return json.createObjectNode().put("node",node).put("propertyIri",iri).set("value",json.valueToTree(value));
  }

  private static ObjectNode named(ObjectNode property,String value,String label,String language) {
    property.withArray("labels").addObject().put("value",value).put("label",label).put("language",language);
    return property;
  }

  private ObjectNode page(ObjectNode root,ObjectNode linked) {
    var page=json.createObjectNode().put("contract","ouf.published-data.v2").put("publicationRef","pub")
        .put("visibleHash","hash").put("count",1).put("heldRows",0).put("linksRestricted",false).putNull("nextCursor");
    var row=page.putArray("items").addObject().put("id",new UUID(0,1).toString());
    row.putArray("properties").add(root);
    var group=row.putArray("groups").addObject().put("path","detail").putNull("nextCursor");
    group.putArray("objects").addObject().put("id",new UUID(0,2).toString()).putArray("properties").add(linked);
    return page;
  }

  @Test void filteredContinuationPreservesTheGroupAndCursor() throws Exception {
    var page=page(property("record","p","1"),property("detail","p","x"));
    ((ObjectNode)page.at("/items/0")).remove("properties");
    var group=(ObjectNode)page.at("/items/0/groups/0");
    group.putArray("objects");
    group.put("nextCursor","a".repeat(107));
    assertThat(project(page).at("/group/nextCursor")).isEqualTo(group.get("nextCursor"));
    group.putNull("nextCursor");
    assertThat(project(page).at("/group/objects")).isEmpty();
  }

  @Test void theRowsThatWaitAreCountedAndNothingElseOfThem() throws Exception {
    var page=page(property("record","p","1"),property("detail","p","x"));
    for (int held:new int[]{0,8}) assertThat(project(page.put("heldRows",held)).path("heldRows").intValue()).isEqualTo(held);
    for (var wrong:List.of(json.getNodeFactory().numberNode(-1),json.getNodeFactory().textNode("8"),json.getNodeFactory().numberNode(1.5),
        json.getNodeFactory().numberNode(1_000_001),json.nullNode())) {
      page.set("heldRows",wrong);
      assertThatThrownBy(()->project(page)).isInstanceOf(IllegalArgumentException.class);
    }
    page.remove("heldRows");
    assertThatThrownBy(()->project(page)).isInstanceOf(IllegalArgumentException.class);
  }

  private byte[] project(JsonNode page,int limit) throws Exception {
    boolean continuation=!page.at("/items/0").has("properties");
    return new PublishedLinks(json,saved,json.createObjectNode(),Set.of()).project(page,continuation,limit);
  }

  private JsonNode project(JsonNode page) throws Exception {return json.readTree(project(page,LIMIT));}

  @Test void namesReachRowsLinkedObjectsAndContinuations() throws Exception {
    var root=named(named(property("record","p",Arrays.asList(A,"libero",B,7)),B,"Secondo",null),A,"Primo","it");
    var page=page(root,named(property("detail","p",A),A,"<b>Erste</b>","de"));
    var result=project(page);
    assertThat(result.at("/rows/0/0")).isEqualTo(json.readTree("""
        {"value":["urn:x:a","libero","urn:x:b",7],"names":[["urn:x:b","Secondo",null],["urn:x:a","Primo","it"]]}
        """));
    var linked=json.readTree("""
        ["D",{"value":"urn:x:a","names":[["urn:x:a","<b>Erste</b>","de"]]}]
        """);
    assertThat(result.at("/groups/0/0/objects/0/0")).isEqualTo(linked);
    ((ObjectNode)page.at("/items/0")).remove("properties");
    assertThat(project(page).at("/group/objects/0/0")).isEqualTo(linked);
  }

  @Test void aLinkedElementSaysHowItIsLinkedToTheRow() throws Exception {
    var routes=Map.of("street",List.of("urn:address","urn:street"),"first",List.of("urn:from","urn:place"),
        "second",List.of("urn:to","urn:place"),"plain",List.of("urn:unknown"));
    var byNode=new HashMap<String,Map<String,String>>(Map.of("record",Map.of("p","P")));
    for (String node:routes.keySet()) byNode.put(node,Map.of("name","Colonna"));
    var file=new RowCsvPractice.Published("saved","kind","pub","File",Map.of(),json.createObjectNode(),List.of(),byNode,routes);
    var terms=json.readTree("""
        {"urn:address":{"labelIt":"ha indirizzo"},"urn:street":{"labelIt":"ha via"},"urn:from":{"labelIt":"da"},
         "urn:to":{"labelIt":"a"},"urn:place":{"labelIt":"ha luogo"},"name":{"labelIt":"nome"}}
        """);
    var page=page(property("record","p","1"),property("street","name","Via Giulia"));
    var groups=(ArrayNode)page.at("/items/0/groups");
    ((ObjectNode)groups.get(0)).put("path","street");
    for (String node:List.of("first","second","plain")) {
      var group=groups.addObject().put("path",node).putNull("nextCursor");
      group.putArray("objects").addObject().put("id",new UUID(1,groups.size()).toString())
          .putArray("properties").add(property(node,"name","x"));
    }
    var shown=json.readTree(new PublishedLinks(json,file,terms,Set.of()).project(page,false,LIMIT)).at("/groups/0");
    // The last step is enough, unless two of them read the same.
    assertThat(shown.findValuesAsText("title")).containsExactly("ha via","da → ha luogo","a → ha luogo","nome");
    assertThat(shown.at("/0/objects/0/0")).isEqualTo(json.valueToTree(List.of("nome","Via Giulia")));
  }

  @Test void publicColumnsOutsideAreNamedWithTheirReason() throws Exception {
    var reserved=RowCsvPractice.Reason.RESERVED;
    var many=java.util.stream.IntStream.range(0,14).mapToObj(i->"c"+i).toList();
    var nodes=new HashMap<String,Map<String,String>>();
    for (String node:List.of("record","detail","comune","data","altro")) nodes.put(node,Map.of("p","P"));
    var file=new RowCsvPractice.Published("saved","kind","pub","File",Map.of(),json.createObjectNode(),List.of(),nodes,Map.of(),List.of(
        new RowCsvPractice.Outside("comune",List.of("comune"),reserved,List.of("codice_struttura"),false),
        new RowCsvPractice.Outside("data",List.of("data_apertura"),reserved,List.of("codice_struttura"),false),
        new RowCsvPractice.Outside("detail",many,RowCsvPractice.Reason.UNLINKED,List.of(),false)));
    var page=page(property("record","p","1"),property("detail","p","x"));
    var terms=json.createObjectNode();
    // Nothing is said when this person already sees every link.
    assertThat(json.readTree(new PublishedLinks(json,file,terms,Set.of()).project(page,false,LIMIT)).has("outside")).isFalse();
    page.put("linksRestricted",true);
    var shown=json.readTree(new PublishedLinks(json,file,terms,Set.of()).project(page,false,LIMIT));
    // A column that this page shows is not outside. The link that nobody explains needs a permission.
    assertThat(shown.get("outside")).isEqualTo(json.readTree("""
        {"permission":true,"causes":[{"reason":"RESERVED","local":false,"columns":["comune","data_apertura"],"columnsMore":0,
          "missing":["codice_struttura"],"missingMore":0}],"more":0}"""));
    nodes.remove("altro");
    ((ObjectNode)page.at("/items/0")).putArray("groups");
    shown=json.readTree(new PublishedLinks(json,file,terms,Set.of()).project(page,false,LIMIT));
    assertThat(shown.at("/outside/permission").booleanValue()).isFalse();
    assertThat(shown.at("/outside/causes/1/columns")).hasSize(10);
    assertThat(shown.at("/outside/causes/1/columnsMore").asInt()).isEqualTo(4);
    // Without a reason in the approval, what is missing is a permission.
    assertThat(project(page).path("linksRestricted").booleanValue()).isTrue();
    assertThat(project(page).has("outside")).isFalse();
  }

  @Test void emptyCellsOfAPublicLinkDoNotAskForAPermission() throws Exception {
    var needed=Set.of("urban.relationship.read","urban.object.read","urban.geometry.read");
    var nodes=Map.of("record",Map.of("p","P"),"detail",Map.of("p","D"),"closed",Map.of("p","C"));
    var file=new RowCsvPractice.Published("saved","kind","pub","File",Map.of(),json.createObjectNode(),List.of(),nodes,Map.of(),
        List.of(new RowCsvPractice.Outside("closed",List.of("chiusa"),RowCsvPractice.Reason.UNLINKED,List.of(),false)),Map.of("detail",needed));
    var page=page(property("record","p","1"),property("detail","p","x")).put("linksRestricted",true);
    ((ObjectNode)page.at("/items/0")).putArray("groups");
    var terms=json.createObjectNode();
    // Every cell of the linked object is empty on this page: nothing is hidden from a person with every right.
    assertThat(json.readTree(new PublishedLinks(json,file,terms,needed).project(page,false,LIMIT))
        .at("/outside/permission")).isEqualTo(BooleanNode.FALSE);
    // Without any one of them UDP never shows the object, and an empty cell would look like missing data.
    for (String missing:needed) {
      var scopes=new HashSet<>(needed);
      scopes.remove(missing);
      assertThat(json.readTree(new PublishedLinks(json,file,terms,scopes).project(page,false,LIMIT))
          .at("/outside/permission")).as(missing).isEqualTo(BooleanNode.TRUE);
    }
  }

  @Test void columnsFollowTheFileAndNotTheAnswer() throws Exception {
    var order=new LinkedHashMap<String,String>();
    for (String column:List.of("z","m","a")) order.put("urn:"+column,column);
    var file=new RowCsvPractice.Published("saved","kind","pub","File",Map.of(),json.createObjectNode(),List.of(),
        Map.of("record",order,"detail",Map.of("p","D")));
    // The first row lacks a value: its columns alone must not decide the order.
    var page=page(property("record","urn:a","1"),property("detail","p",A));
    var second=((ArrayNode)page.get("items")).addObject().put("id",new UUID(0,3).toString());
    second.putArray("properties").add(property("record","urn:m","2")).add(property("record","urn:z","3"));
    second.putArray("groups");
    page.put("count",2);
    var result=json.readTree(new PublishedLinks(json,file,json.createObjectNode(),Set.of()).project(page,false,LIMIT));
    assertThat(result.path("columns")).isEqualTo(json.valueToTree(List.of("z","m","a")));
    assertThat(result.path("rows")).isEqualTo(json.readTree("[[null,null,\"1\"],[\"3\",\"2\",null]]"));
  }

  @Test void withoutNamesTheProjectionIsUnchanged() throws Exception {
    var plain=page(property("record","p",List.of(A,B)),property("detail","p",A));
    var result=project(plain);
    assertThat(result.at("/rows/0/0")).isEqualTo(json.valueToTree(List.of(A,B)));
    assertThat(result.at("/groups/0/0/objects/0/0/1").textValue()).isEqualTo(A);
    assertThat(new String(project(plain,LIMIT),StandardCharsets.UTF_8)).doesNotContain("names");
  }

  @Test void malformedNamesInvalidateTheResponse() throws Exception {
    var bad=new ArrayList<ObjectNode>();
    bad.add(named(property("record","p",A),B,"Altro","it"));
    bad.add(named(property("record","p",A),A+" ","Altro","it"));
    bad.add(named(property("record","p",7),"7","Sette","it"));
    bad.add(named(named(property("record","p",A),A,"Primo","it"),A,"Primo","it"));
    for (String label:List.of("","x".repeat(513),"a\nb","a\u0085b")) bad.add(named(property("record","p",A),A,label,"it"));
    for (String language:List.of("","it_IT","italiano-","-it")) bad.add(named(property("record","p",A),A,"Primo",language));
    for (String entry:List.of("null","[]","{}","\"Primo\"","[null]","[[]]","[{\"value\":\"urn:x:a\",\"label\":\"Primo\"}]",
        "[{\"value\":\"urn:x:a\",\"label\":7,\"language\":\"it\"}]","[{\"value\":\"urn:x:a\",\"label\":\"Primo\",\"language\":1}]",
        "[{\"value\":\"urn:x:a\",\"label\":\"Primo\",\"language\":\"it\",\"kind\":\"PREF\"}]"))
      bad.add(property("record","p",A).set("labels",json.readTree(entry)));
    bad.add(named(property("record","p",A),A,"Primo","it").put("other",1));
    bad.add(property("record","p",A).put("other",1));
    for (var root:bad) assertThatThrownBy(()->project(page(root,property("detail","p",A)))).as(root.toString())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->project(page(property("record","p",A),named(property("detail","p",A),B,"Altro","it"))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(project(page(named(property("record","p",A),A,"\uD83C\uDFDB".repeat(512),"zh-hant-tw"),
        property("detail","p",A))).at("/rows/0/0/names/0/2").textValue()).isEqualTo("zh-hant-tw");
  }

  @Test void namesGiveWayToRowsAtTheSizeLimit() throws Exception {
    var plain=page(property("record","p",A),property("detail","p",A));
    var full=page(named(property("record","p",A),A,"Primo","it"),named(property("detail","p",A),A,"Primo","it"));
    // Repeated headings are compacted before any name is given up.
    int complete=project(full,LIMIT).length;
    assertThat(json.readTree(project(full,complete)).at("/rows/0/0/names")).hasSize(1);
    int room=complete;
    while (new String(project(full,room),StandardCharsets.UTF_8).contains("names")) room--;
    var reduced=json.readTree(project(full,room));
    assertThat(reduced.path("rows")).isEqualTo(project(plain).path("rows"));
    assertThat(reduced.at("/groups/0/0/objects/0/0/1").textValue()).isEqualTo(A);
  }

  @Test void contractDeclaresTheClosedList() throws Exception {
    var schema=json.readTree(Files.readAllBytes(Path.of("contracts/ouf.published-data.v2/ouf.published-data.v2.schema.json")));
    var property=schema.at("/$defs/property");
    assertThat(property.at("/properties/labels/items/$ref").textValue()).isEqualTo("#/$defs/label");
    assertThat(property.path("required").toString()).doesNotContain("labels");
    var label=schema.at("/$defs/label");
    assertThat(label.path("additionalProperties").booleanValue()).isFalse();
    assertThat(label.path("required")).hasSize(3);
    assertThat(schema.path("examples").toString()).contains("\"labels\":[{");
  }
}
