package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.OpenDataSettings.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Build the wire rule from the approved plan. The browser never supplies visibility, families or known entries. */
final class OpenDataRule {
  static final String INVALID="OPEN_DATA_INVALID";
  static final String LOCAL="urn:ouf:csv:local-key:v1";
  static final Set<String> ACCEPTABLE=Set.of("LOCATION","FORMULA","IBAN","EMAIL","PHONE","PLATE","NAME_SHAPE");
  private final OpenDataFamilies families;
  private final OpenDataSettings config;
  final ObjectNode form=JSON.createObjectNode();

  record Key(String node,String iri) {
    Key(JsonNode c) { this(c.required("node").textValue(),c.required("iri").textValue()); }
    ObjectNode json() { return JSON.createObjectNode().put("node",node).put("iri",iri); }
  }
  static boolean accepted(JsonNode rule,JsonNode column,String signal) {
    var key=new Key(column);
    for(var a:rule.path("accepted")) if(signal.equals(a.path("signal").asText()) && key.equals(new Key(a))) return true;
    return false;
  }

  OpenDataRule(VisibilityPlan plan,JsonNode visibility,OpenDataFamilies families,JsonNode signals) {
    this.families=families;
    config=families.settings;
    form.put("person",families.person).put("organization",families.organization).put("root",families.root)
        .put("base",config.publicBaseUrl()).put("license",config.license())
        .put("reviewOffice",config.offices().get(config.reviewOffice()));
    if(config.objectUrlEnabled()) {
      form.put("objectUrl",true);
      boolean stable=false;
      for(var group:plan.model.at("/plan/groups")) if("INCLUDE".equals(group.path("action").asText())
          && group.path("key").isArray() && !group.get("key").isEmpty()) stable=true;
      form.put("stableIdentity",stable && !RowCsvNumbers.keyless(plan.model));
    }
    form.set("themes",JSON.valueToTree(config.themes()));
    form.set("frequencies",JSON.valueToTree(config.frequencies()));
    form.set("offices",JSON.valueToTree(config.offices()));
    form.set("categories",JSON.valueToTree(config.hvdCategories()));
    var columns=form.putArray("columns");
    var open=VisibilityWire.iris(visibility.at("/open/columns"));
    var links=VisibilityWire.iris(visibility.at("/open/links"));
    var paths=RowCsvPractice.routes(plan.model);
    var maps=RowModel.index(plan.model.at("/plan/valueMaps"),"valueMapRef");
    var leaves=RowModel.index(plan.model.at("/plan/leaves"),"field");
    for(var field:plan.model.at("/source/projection/header")) {
      var leaf=leaves.get(field.asText());
      if(leaf==null || !RowV2.openable(leaf) || RowLocalKey.technical(leaf)) continue;
      String node=leaf.at("/target/node").asText(),iri=leaf.at("/target/propertyIri").asText();
      if("dataset".equals(node)) continue;
      var c=new Key(node,iri).json().put("field",field.asText()).put("subject",families.subject(node))
          .put("open",open.contains(iri) && links.containsAll(paths.getOrDefault(node,List.of())))
          .put("linkClosed",open.contains(iri) && !links.containsAll(paths.getOrDefault(node,List.of())))
          .put("personal",families.reaches(node,iri,config.personRoots()))
          .put("warning",RowCsvAccess.warning(field.asText(),Collections.emptyIterator())!=null)
          .put("previousWarning",plan.warnings.has(field.asText()))
          .put("location",families.reaches(node,iri,config.addressRoots())
              || ValueReader.DATATYPES.get("geometry").equals(RowCsvCompiler.materializedType(leaf)));
      if(config.objectUrlEnabled() && "record".equals(node))
        c.put("describesRow",!Set.of("IDENTITY","METADATA").contains(leaf.at("/target/role").asText()));
      var map=maps.get(leaf.path("valueMapRef").asText());
      if(map!=null) {
        var entries=c.putObject("entries");
        for(var e:map.at("/definition/entries")) entries.put(e.required("concept").asText(),e.required("code").asText());
        // External indexes have no entries in the model. Bind curated labels to the exact approved index.
        if("INDEX_REF".equals(map.at("/definition/kind").asText())) {
          var choices=config.indexedChoices().get(map.path("definitionSha256").asText());
          if(choices!=null) entries.setAll(JSON.<ObjectNode>valueToTree(choices));
        }
      }
      columns.add(c);
    }
    for(var signal:signals) if(LOCAL.equals(signal.path("iri").textValue())) {
      columns.add(new Key("record",LOCAL).json().put("open",false).put("field","Codice interno della riga (non esce)"));
      break;
    }
  }

  private static String text(JsonNode n,String key,int max) {
    var value=n.path(key).textValue();
    require(value!=null && !value.isBlank() && value.codePointCount(0,value.length())<=max &&
        value.codePoints().noneMatch(c->c<32 && c!=9 && c!=10 && c!=13),INVALID);
    return value;
  }
  private static String answer(JsonNode input,String key) {
    String value=text(input,key,8);
    require(Set.of("YES","NO","UNKNOWN").contains(value),INVALID);
    return value;
  }
  private static String option(JsonNode n,String key,Map<String,String> list) {
    var value=text(n,key,128);
    require(list.containsKey(value),INVALID);
    return value;
  }
  private static List<JsonNode> array(JsonNode input,String key,int limit) {
    var items=input.path(key);
    require(items.isArray() && items.size()<=limit,INVALID);
    var result=new ArrayList<JsonNode>();
    items.forEach(result::add);
    return result;
  }

  ObjectNode build(JsonNode input,JsonNode signals,JsonNode evidence) {
    require(!families.person && input.isObject(),INVALID);
    if(config.objectUrlEnabled()) {
      OpenDataObjects.current(form.path("stableIdentity").asBoolean());
      for(var column:input.path("columns")) OpenDataObjects.header(column.path("header").textValue());
    }
    var fields=Set.of("name","title","description","office","frequency","theme","territorial","hvd","category",
        "answer","reason","criterion","out","columns","accepted","rows");
    input.fieldNames().forEachRemaining(field->require(fields.contains(field),INVALID));
    String name=text(input,"name",80);
    require(name.matches("[a-z0-9]+(-[a-z0-9]+)*") && !Set.of("catalogo","ente","ufficio").contains(name),INVALID);
    var result=JSON.createObjectNode().put("name",name).put("title",text(input,"title",200))
        .put("description",text(input,"description",4000)).put("theme",THEME+option(input,"theme",config.themes()))
        .put("frequency",FREQUENCY+option(input,"frequency",config.frequencies()))
        .put("office",option(input,"office",config.offices())).put("territorial",answer(input,"territorial").equals("YES"));
    if(answer(input,"hvd").equals("YES")) result.put("hvd",HVD+option(input,"category",config.hvdCategories()));
    else result.putNull("hvd");
    String answer=text(input,"answer",12);
    var person=result.putObject("person").put("answer",answer).put("reason",text(input,"reason",1000));
    var criteria=person.putArray("rowCriteria");
    if("SOME_ROWS".equals(answer)) {
      var out=VisibilityWire.iris(input.path("out"));
      require(!out.isEmpty(),INVALID);
      require(input.path("criterion").size()==2,INVALID);
      var key=new Key(input.path("criterion"));
      for(var c:form.get("columns")) if(key.equals(new Key(c))) {
        var known=new TreeSet<String>();
        c.path("entries").fieldNames().forEachRemaining(known::add);
        require(known.containsAll(out) && known.size()>out.size(),INVALID);
        known.removeAll(out);
        var criterion=key.json();
        criterion.set("out",JSON.valueToTree(out));
        criterion.set("known",JSON.valueToTree(known));
        criteria.add(criterion);
      }
      require(criteria.size()==1,INVALID);
    } else require("THINGS".equals(answer) && !families.organization,INVALID);

    var accepts=result.putArray("accepted");
    var checked=new HashSet<Key>();
    for(var a:array(input,"accepted",8192)) {
      require(a.size()==3,INVALID);
      var key=new Key(a);
      String signal=text(a,"signal",32);
      if("HEADER".equals(signal)) { checked.add(key); continue; }
      require(ACCEPTABLE.contains(signal),INVALID);
      boolean seen=false;
      for(var s:signals) if(key.equals(new Key(s)) && signal.equals(s.path("signal").asText())) seen=true;
      if("LOCATION".equals(signal)) for(var c:form.get("columns"))
        if(key.equals(new Key(c)) && c.path("location").asBoolean()) seen=true;
      require(seen,INVALID);
      accepts.add(key.json().put("signal",signal));
    }
    var selected=new LinkedHashMap<Key,String>();
    for(var c:array(input,"columns",1024)) {
      require(c.size()==3,INVALID);
      var header=text(c,"header",63);
      require(header.matches("[a-z][a-z0-9_]*") && selected.put(new Key(c),header)==null,INVALID);
    }
    var headers=new HashSet<>(Set.of("id"));
    var columns=result.putArray("columns");
    for(var c:form.get("columns")) {
      var key=new Key(c);
      String header=selected.remove(key);
      if(header==null) continue;
      require(c.path("open").asBoolean() && !c.path("personal").asBoolean() && !LOCAL.equals(key.iri)
          && (!c.path("warning").asBoolean() || checked.contains(key))
          && (!c.path("location").asBoolean() || accepted(result,c,"LOCATION"))
          && headers.add(header),INVALID);
      if(c.has("entries")) require(headers.add(header+"_uri") && headers.add(header+"_fino_al"),INVALID);
      columns.add(key.json().put("header",header));
    }
    require(!columns.isEmpty() && selected.isEmpty(),INVALID);
    if(config.objectUrlEnabled()) {
      boolean described=false;
      for(var c:form.get("columns")) if(c.path("describesRow").asBoolean())
        for(var included:columns) if(new Key(c).equals(new Key(included))) described=true;
      require(described,INVALID);
    }
    for(var a:accepts) if("FORMULA".equals(a.get("signal").asText())) {
      boolean included=false;
      for(var c:columns) if(new Key(a).equals(new Key(c))) included=true;
      require(included,INVALID);
    }
    var rows=result.putArray("rows");
    var ids=new HashSet<UUID>();
    for(var choice:array(input,"rows",1000)) {
      require(choice.size()==3,INVALID);
      var id=VisibilityWire.uuid(choice.path("id"));
      var digest=choice.path("valueHash").asText();
      require(ids.add(id) && digest.matches("sha256:[a-f0-9]{64}") && choice.path("publish").isBoolean()
          && digest.equals(evidence.path(id.toString()).textValue()),INVALID);
      rows.addObject().put("id",id.toString()).put("valueHash",digest).put("publish",choice.get("publish").asBoolean());
    }
    return result;
  }

  static void bindTerms(ObjectNode rule,JsonNode model,JsonNode verified) {
    var set=model.requiredAt("/catalog/publicationSetId");
    var leaves=new HashMap<Key,JsonNode>();
    for(var leaf:model.at("/plan/leaves")) if("INCLUDE".equals(leaf.path("action").asText())) {
      var key=new Key(leaf.at("/target/node").asText(),leaf.at("/target/propertyIri").asText());
      leaves.put(key,leaf);
    }
    for(var column:rule.required("columns")) {
      var key=new Key(column);
      var leaf=leaves.get(key);
      var term=verified.path(key.iri());
      require(leaf!=null && "PROPERTY".equals(term.path("artifactType").asText())
          && set.equals(term.path("publicationSetId")),INVALID);
      var datatype=RowCsvCompiler.materializedType(leaf);
      boolean numeric=ValueReader.DATATYPES.get("integer").equals(datatype) || ValueReader.DATATYPES.get("decimal").equals(datatype);
      var scheme=leaf.at("/codelist/rule/target/schemeIri");
      if(!numeric && !term.has("unit") && !term.has("vocabularyRef") && !scheme.isTextual()) continue;
      // National properties exist without a unit. The number still goes out with its type.
      if(numeric && !term.hasNonNull("unit") && !term.has("vocabularyRef")) continue;
      var metadata=((ObjectNode)column).putObject("term");
      var label=text(term,"labelIt",200);
      require(label.codePoints().noneMatch(Character::isISOControl),INVALID);
      metadata.put("label",label)
          .put("revisionId",RowCsvTermPlan.uuid(term.path("revisionId")))
          .put("semanticVersion",RowCsvTermPlan.text(term.path("semanticVersion"),128))
          .put("publicationSetId",RowCsvTermPlan.uuid(set));
      if(numeric) {
        require(datatype.equals(term.path("datatype").textValue()) && !term.has("vocabularyRef") && term.hasNonNull("unit"),INVALID);
        metadata.put("datatype",datatype);
        metadata.set("unit",term.get("unit"));
      } else {
        // A national property seldom names its list. The list is then the one of the approved plan, never a different one.
        require(!term.has("unit") && !term.has("datatype") && scheme.isTextual()
            && (!term.has("vocabularyRef") || scheme.equals(term.get("vocabularyRef"))) && ValueReader.DATATYPES.get("concept").equals(datatype),INVALID);
        metadata.set("vocabularyRef",scheme);
      }
    }
    require(size(rule)<=262144,INVALID);
  }

  static boolean ready(JsonNode rule,JsonNode draft) {
    // UDP counts signals before filtering. Only FILE rows contribute to rows,
    // including individual approvals whose valueHash still matches.
    var rows=draft.path("rows");
    return "READY".equals(draft.path("status").asText()) && draft.path("signals").isArray()
        && rows.isIntegralNumber() && rows.canConvertToLong() && rows.longValue()>0;
  }
}
