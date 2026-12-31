package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.HttpStatus;

/** Closed HUMAN commands and deterministic composition over the original MCP representation. */
public final class RowCsvMeanings {
  static final String INVALID="CSV_MEANING_OFFERS_INVALID";
  static final String REQUIRED="CSV_MEANING_REVIEW_REQUIRED";
  static final String SELECTION="CSV_MEANING_SELECTION_INVALID";
  private static final String HASH="sha256:[0-9a-f]{64}";
  static String referenceKind(JsonNode leaf) {
    if(!"INCLUDE".equals(leaf.path("action").textValue()) || !"record".equals(leaf.at("/target/node").textValue())
        || !"PROPERTY".equals(leaf.at("/target/role").textValue()) || !leaf.path("dependsOn").isEmpty()
        || leaf.has("constructor") || leaf.has("nativeList") || leaf.has("valueMapRef") || leaf.has("codelist")) return null;
    for(var reader:ValueReader.values()) if(reader.name().equals(leaf.path("reader").textValue()))
      return switch(reader.output) {
        case "string" -> "TEXT";
        case "integer","boolean","datetime","date","decimal" -> reader.output.toUpperCase(Locale.ROOT);
        default -> null;
      };
    return null;
  }

  private RowCsvMeanings() {}

  public record Command(String configurationHash,int expectedVersion,UUID key,boolean complete,JsonNode columns)
      implements RowCsvAccess.ReviewCommand {}

  public static Command parseCommand(byte[] bytes) {
    if (bytes.length>256*1024) throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,SELECTION,SELECTION);
    try {
      var body=parse(bytes);
      var columns=body.path("columns");
      var version=body.path("expectedVersion");
      var key=body.path("commandKey").asText();
      var digest=body.path("configurationHash").asText();
      require(body.size()==6 && "ouf.csv-meaning-selection.v1".equals(body.path("contract").textValue())
          && version.isInt() && version.intValue()>0 && digest.matches(HASH)
          && UUID.fromString(key).toString().equals(key) && body.path("complete").isBoolean()
          && columns.isArray() && !columns.isEmpty() && columns.size()<=1024,SELECTION);
      int previous=-1;
      for (var c:columns) {
        var index=c.path("ordinal");
        var action=c.path("action").asText();
        boolean select="SELECT".equals(action);
        require(c.isObject() && c.size()==(select?5:4) && index.isInt() && index.intValue()>previous
            && index.intValue()<1024 && Set.of("SELECT","EXCLUDE","KEEP").contains(action)
            && (!select || c.path("optionId").asText().matches(HASH))
            && c.path("open").isBoolean() && c.path("checked").isBoolean()
            && (!c.get("checked").booleanValue() || c.get("open").booleanValue())
            && (!"EXCLUDE".equals(action) || !c.get("open").booleanValue()),SELECTION);
        previous=index.intValue();
      }
      return new Command(digest,version.intValue(),UUID.fromString(key),body.get("complete").booleanValue(),columns);
    } catch (IllegalArgumentException invalid) {
      throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,SELECTION,SELECTION);
    }
  }

  private static boolean text(JsonNode value,int limit) {
    return value.isTextual() && value.textValue().codePointCount(0,value.textValue().length())<=limit
        && !value.textValue().contains("\u0000");
  }

  static void validate(ObjectNode base,JsonNode offers) {
    validate(base,offers,null);
  }

  static void validate(ObjectNode base,JsonNode offers,RowCsvReaderProofs proofs) {
    String marker=proofs==null?null:hash(proofs.transport());
    var header=base.at("/source/projection/header");
    var columns=offers.path("columns");
    require(RowV2.is(base) && RowV2.columnPolicy(base) && header.isArray(),INVALID);
    require(offers.isObject() && offers.size()==5 && canonical(offers).getBytes(StandardCharsets.UTF_8).length<=1048576
        && "ouf.csv-meaning-offers.v1".equals(offers.path("contract").textValue())
        && base.at("/catalog/publicationSetId").equals(offers.get("publicationSetId"))
        && UUID.fromString(offers.path("publicationSetId").asText()).toString().equals(offers.get("publicationSetId").textValue())
        && base.at("/plan/roots/record").equals(offers.get("rowClassRef"))
        && offers.path("ruleVersion").isTextual() && !offers.get("ruleVersion").asText().isBlank()
        && columns.isArray() && columns.size()==header.size() && !columns.isEmpty() && columns.size()<=1024,INVALID);
    RowV2.csvAccess(base,true);
    var fields=RowModel.index(base.at("/plan/leaves"),"field");
    var keys=new HashSet<String>();
    for (var group:base.at("/plan/groups")) keys.addAll(RowModel.strings(group.path("key")));
    var nodes=new HashMap<String,JsonNode>();
    var original=RowModel.index(base.at("/plan/nodes"),"id");
    var evidence=RowModel.index(base.path("evidence"),"id");
    require(evidence.containsKey("file"),INVALID);
    var names=RowModel.strings(header);
    require(names.size()==header.size() && fields.keySet().equals(names) && names.containsAll(keys),INVALID);
    for (int i=0;i<columns.size();i++) {
      var col=columns.get(i);
      var options=col.path("options");
      var field=header.get(i);
      boolean key=keys.contains(field.asText());
      var current=fields.get(field.asText());
      require(col.isObject() && col.size()==5 && col.path("ordinal").isInt() && col.get("ordinal").intValue()==i
          && (key?"KEY":"VALUE").equals(col.path("use").textValue()) && col.path("complete").isBoolean()
          && options.isArray() && options.size()<=5 && (!key || options.size()==1)
          && (options.isEmpty()?Set.of("EMPTY","UNKNOWN_HEADING").contains(col.path("state").asText()):
              "READY".equals(col.path("state").textValue())) && current!=null,INVALID);
      var ids=new HashSet<String>();
      boolean covered="EXCLUDE".equals(current.path("action").asText());
      for (var option:options) {
        var leaf=option.path("leaf");
        var id=option.path("optionId").asText();
        require(option.isObject() && option.size()==8 && ids.add(id)
            && text(option.path("label"),90) && !option.get("label").asText().isBlank()
            && text(option.path("definition"),300) && option.path("path").isArray() && option.path("reasons").isArray()
            && option.path("nodes").isArray() && option.path("evidence").isArray()
            && leaf.isObject() && field.equals(leaf.get("field")) && "INCLUDE".equals(leaf.path("action").asText())
            && "RESTRICTED".equals(leaf.path("dataAccessLabel").asText())
            && RowV2.RESTRICTED_REASON.equals(leaf.path("accessReason").asText())
            && RowV2.CSV_POLICY.equals(leaf.path("policyRef").asText())
            && id.equals(hash(((ObjectNode)option).deepCopy().retain("leaf","nodes","evidence"))),INVALID);
        for (var step:option.get("path")) require(text(step,90),INVALID);
        for (var reason:option.get("reasons")) require(reason.asText().matches("[A-Za-z0-9_.:-]+") && reason.isTextual(),INVALID);
        checkLeaf(leaf,key);
        require(names.containsAll(RowModel.strings(leaf.get("dependsOn"))) && !leaf.path("reason").asText().isBlank(),INVALID);
        boolean same=leaf.equals(current);
        String parent="record";
        var path=JSON.createArrayNode();
        for (var node:option.get("nodes")) {
          RowSchema.V2.part("node",node);
          require(node.path("portion").asText().isEmpty() && parent.equals(node.path("parent").asText()),INVALID);
          for (var step:node.get("path")) {
            path.addArray().add(step.get("propertyIri")).add(step.get("classIri"));
            require(keys.containsAll(RowModel.strings(step.get("key"))),INVALID);
          }
          parent="n-"+hash(path).substring(7,31);
          require(parent.equals(node.get("id").asText()),INVALID);
          merge(nodes,node,INVALID);
          same &= node.equals(original.get(parent));
        }
        require(parent.equals(leaf.at("/target/node").asText()),INVALID);
        var cited=RowModel.strings(leaf.get("evidenceRefs"));
        var refs=new HashSet<>(cited);
        refs.remove("file");
        for (var proof:option.get("evidence")) {
          var name=proof.path("id").asText();
          var full=RowCsvReaderBinding.optionProof(proof,proofs,marker,i,leaf);
          RowSchema.V2.part("evidence",full);
          require(refs.remove(name) && Set.of("DECLARED","OBSERVED").contains(proof.get("kind").asText()),INVALID);
          same &= proof.equals(evidence.get(name));
        }
        require(refs.isEmpty(),INVALID);
        for (var node:option.get("nodes")) for (var ref:node.get("evidenceRefs"))
          require("file".equals(ref.asText()) || cited.contains(ref.asText()),INVALID);
        covered |= same;
      }
      require(covered && (!key || "INCLUDE".equals(current.path("action").asText())),INVALID);
    }
  }

  private static void checkLeaf(JsonNode leaf,boolean key) {
    if (RowLocalKey.technical(leaf)) {
      require(key,INVALID);
      RowSchema.localLeaf(leaf);
      return;
    }
    RowCsvCompiler.leafDatatype(leaf);
    var proposal=leaf.path("codelist");
    if (CodelistCsvV2.proposalContract(proposal) || CodelistPractice.PROPOSAL.equals(proposal.path("contract").asText())) {
      require("VALUE_MAP_V2".equals(leaf.path("reader").asText()) && !leaf.has("valueMapRef")
          && "CONCEPT".equals(leaf.at("/target/role").asText()) && !leaf.has("constructor")
          && !leaf.has("nativeList") && !leaf.has("transformations"),INVALID);
      if (CodelistCsvV2.proposalContract(proposal)) {
        CodelistCsvV2.schema(proposal).proposal(proposal);
        CodelistCsvV2.target(leaf,proposal);
      } else {
        RowSchema.Codes.PROPOSAL.verify(proposal);
        for (var name:List.of("propertyIri","node")) require(proposal.required(name).equals(leaf.path("target").get(name)),INVALID);
        for (var name:List.of("field","dependsOn")) require(proposal.required(name).equals(leaf.get(name)),INVALID);
      }
      // The verified value map does not exist until the queued vocabulary check.
      var shape=(ObjectNode)leaf.deepCopy();
      shape.remove("codelist");
      shape.put("reader","IDENTITY").withObject("/target").put("role","PROPERTY");
      RowSchema.V2.part("leaf",shape);
    } else RowSchema.V2.part("leaf",leaf);
  }

  private static void merge(Map<String,JsonNode> items,JsonNode item,String code) {
    var old=items.putIfAbsent(item.required("id").asText(),item);
    require(old==null || old.equals(item),code);
  }

  private static JsonNode option(JsonNode column,JsonNode choice) {
    for (var option:column.path("options"))
      if (option.get("optionId").equals(choice.get("optionId"))) return option;
    return null;
  }

  // Each check of a column issues a new receipt, which does not change what the person chose.
  private static boolean sameMeaning(JsonNode a,JsonNode b) {
    return a.isObject() && b.isObject() && withoutReceipts(a).equals(withoutReceipts(b));
  }

  private static JsonNode sameMeaning(JsonNode column,JsonNode earlier,JsonNode choice) {
    var exact=option(column,choice);
    var chosen=option(earlier,choice);
    if (exact!=null || chosen==null) return exact;
    for (var option:column.path("options")) if (sameMeaning(option,chosen)) return option;
    return null;
  }

  private static JsonNode withoutReceipts(JsonNode option) {
    var part=((ObjectNode)option.deepCopy()).retain("leaf","nodes","evidence");
    part.withArray("evidence").removeIf(e->e.path("id").asText().startsWith("assessment-"));
    return part;
  }

  private static JsonNode selected(JsonNode col,JsonNode choice) {
    boolean key="KEY".equals(col.path("use").textValue());
    return switch (choice.path("action").asText()) {
      case "KEEP" -> { require(key && col.path("options").size()==1,SELECTION); yield col.at("/options/0"); }
      case "EXCLUDE" -> { require(!key && !choice.path("open").asBoolean(),SELECTION); yield null; }
      case "SELECT" -> {
        var part=option(col,choice);
        require(!key && part!=null,SELECTION);
        yield part;
      }
      default -> throw new IllegalArgumentException(SELECTION);
    };
  }

  /** A combination that cannot be verified, with every column involved. The page explains the reason. */
  record Conflict(String reason,List<Integer> columns) {
    static Map<String,Object> report(List<Conflict> conflicts) {
      return Map.of("conflicts",conflicts.stream().map(Conflict::columns).toList(),
          "conflictReasons",conflicts.stream().map(Conflict::reason).toList());
    }
    static DomainFailure failure(String code,Conflict conflict) {
      return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,code,code,report(List.of(conflict)));
    }
  }

  static DomainFailure rejected(JsonNode before,JsonNode after,String reason) {
    // A missing property concerns the whole record, including when every value was excluded.
    if ("CSV_RECORD_PROPERTY_REQUIRED".equals(reason))
      return Conflict.failure(SELECTION,new Conflict(reason,List.of()));
    var prior=RowModel.index(before.at("/plan/leaves"),"field");
    var next=RowModel.index(after.at("/plan/leaves"),"field");
    var changed=new ArrayList<Integer>();
    var header=before.at("/source/projection/header");
    for (int i=0;i<header.size();i++)
      if (!Objects.equals(prior.get(header.get(i).asText()),next.get(header.get(i).asText()))) changed.add(i);
    return Conflict.failure(SELECTION,new Conflict("COMBINATION",changed));
  }

  // These are the rules of compose, RowCsvAccess and PropertyIndex, read by column. Columns still to be
  // decided do not count.
  static List<Conflict> conflicts(JsonNode base,JsonNode offers,JsonNode choices,JsonNode warnings) {
    var header=base.at("/source/projection/header");
    var positions=new HashMap<String,Integer>();
    for (int i=0;i<header.size();i++) positions.put(header.get(i).asText(),i);
    var chosen=new TreeMap<Integer,JsonNode>();
    var excluded=new TreeSet<Integer>();
    for (var choice:choices) {
      int i=choice.get("ordinal").intValue();
      var col=offers.path("columns").path(i);
      require(col.isObject(),SELECTION);
      boolean open=choice.path("open").booleanValue();
      try {
        var part=selected(col,choice);
        if (part==null) excluded.add(i);
        else {
          RowCsvAccess.checkOpening(part.get("leaf"),open,choice.path("checked").booleanValue(),warnings);
          chosen.put(i,part.get("leaf").<ObjectNode>deepCopy().put("dataAccessLabel",open?"OPEN":"RESTRICTED"));
        }
      } catch (IllegalArgumentException invalid) {
        boolean personal=RowCsvAccess.PERSONAL.equals(invalid.getMessage());
        throw Conflict.failure(personal?RowCsvAccess.PERSONAL:SELECTION,new Conflict(personal?"PERSONAL":"COLUMN",List.of(i)));
      }
    }
    var found=new ArrayList<Conflict>();
    var targets=new LinkedHashMap<List<String>,List<Integer>>();
    var properties=new LinkedHashMap<String,List<Integer>>();
    for (var entry:chosen.entrySet()) if (!RowLocalKey.technical(entry.getValue())) {
      var target=entry.getValue().path("target");
      String property=target.path("propertyIri").asText();
      targets.computeIfAbsent(List.of(target.path("node").asText(),property),k->new ArrayList<>()).add(entry.getKey());
      properties.computeIfAbsent(property,k->new ArrayList<>()).add(entry.getKey());
    }
    for (var group:targets.values()) if (group.size()>1) found.add(new Conflict("SAME_MEANING",group));
    for (var group:properties.values()) {
      // The same column set is already explained when all of them also share the element described.
      String reason=null;
      for (int i:group) {
        var mismatch=RowCsvCompiler.PropertyIndex.mismatch(chosen.get(group.getFirst()),chosen.get(i));
        if (mismatch!=null && reason==null) reason=RowCsvAccess.CONFLICT.equals(mismatch)?"ACCESS":"RULE";
      }
      if (reason!=null && !targets.containsValue(group)) found.add(new Conflict(reason,group));
    }
    for (var entry:chosen.entrySet()) {
      var leaf=entry.getValue();
      var inputs=new HashSet<>(RowModel.strings(leaf.path("dependsOn")));
      for (var input:leaf.at("/constructor/inputs")) inputs.add(input.path("fieldName").asText());
      var absent=new TreeSet<Integer>();
      var closed=new TreeSet<Integer>();
      for (var input:inputs) {
        Integer i=positions.get(input);
        if (i==null) continue;
        if (excluded.contains(i)) absent.add(i);
        else if (chosen.containsKey(i) && "OPEN".equals(leaf.get("dataAccessLabel").asText())
            && !"OPEN".equals(chosen.get(i).get("dataAccessLabel").asText())) closed.add(i);
      }
      if (!absent.isEmpty()) found.add(together("DEPENDENCY",absent,entry.getKey()));
      if (!closed.isEmpty()) found.add(together("ACCESS_TOGETHER",closed,entry.getKey()));
    }
    var conditions=new TreeSet<Integer>();
    for (var group:base.at("/plan/groups")) for (var condition:group.path("when")) {
      Integer i=positions.get(condition.path("field").asText());
      if (i!=null && excluded.contains(i)) conditions.add(i);
    }
    for (int i:conditions) found.add(new Conflict("CONDITION",List.of(i)));
    return found;
  }

  private static Conflict together(String reason,TreeSet<Integer> inputs,int column) {
    inputs.add(column);
    return new Conflict(reason,List.copyOf(inputs));
  }

  private static ObjectNode excluded(String field) {
    var leaf=JSON.createObjectNode().put("field",field).put("verdict","ABSTAIN").put("action","EXCLUDE")
        .put("reason","Esclusa dalla persona in THS.").put("policyRef",RowV2.CSV_POLICY)
        .put("dataAccessLabel","RESTRICTED").put("accessReason",RowV2.RESTRICTED_REASON);
    leaf.putArray("evidenceRefs").add("file");
    leaf.putArray("alternatives");
    leaf.putArray("dependsOn");
    return leaf;
  }

  static ObjectNode compose(ObjectNode base,JsonNode offers,JsonNode choices,JsonNode warnings) {
    var conflicts=conflicts(base,offers,choices,warnings);
    var columns=offers.get("columns");
    var missing=new TreeSet<Integer>();
    for (int i=0;i<columns.size();i++) missing.add(i);
    for (var choice:choices) require(missing.remove(choice.get("ordinal").intValue()),SELECTION);
    if (!conflicts.isEmpty() || !missing.isEmpty()) {
      String code=conflicts.isEmpty()?"CSV_MEANING_INCOMPLETE":"CSV_MEANING_CONFLICT";
      var details=new HashMap<>(Conflict.report(conflicts));
      details.put("missing",missing);
      throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,code,code,details);
    }
    var next=base.deepCopy();
    var plan=(ObjectNode)next.get("plan");
    var leaves=RowModel.index(plan.get("leaves"),"field");
    var nodes=new LinkedHashMap<String,JsonNode>();
    var evidence=new LinkedHashMap<String,JsonNode>();
    for (var proof:base.path("evidence"))
      if (Set.of("file",RowCsvReaderBinding.MARKER).contains(proof.path("id").asText())) merge(evidence,proof,SELECTION);
    var open=new ArrayList<Integer>();
    var checked=new ArrayList<Integer>();
    var maps=new HashSet<String>();
    int i=0;
    for (var choice:choices) {
      require(i==choice.get("ordinal").intValue(),SELECTION);
      var part=selected(columns.get(i),choice);
      String field=base.at("/source/projection/header").get(i).asText();
      if (part==null) leaves.put(field,excluded(field));
      else {
        for (var node:part.get("nodes")) merge(nodes,node,INVALID);
        for (var proof:part.get("evidence")) merge(evidence,proof,SELECTION);
        var leaf="KEEP".equals(choice.path("action").asText())?leaves.get(field):part.get("leaf");
        leaves.put(field,leaf);
        if (leaf.has("valueMapRef")) maps.add(leaf.get("valueMapRef").asText());
        if (choice.get("open").booleanValue()) open.add(i);
        if (choice.get("checked").booleanValue()) checked.add(i);
      }
      i++;
    }
    var included=new HashSet<String>();
    for (var entry:leaves.entrySet())
      if ("INCLUDE".equals(entry.getValue().path("action").asText())) included.add(entry.getKey());
    for (var leaf:leaves.values())
      require(included.containsAll(RowModel.strings(leaf.path("dependsOn"))),SELECTION);
    for (var group:plan.get("groups")) for (var condition:group.path("when"))
      require(included.contains(condition.path("field").asText()),SELECTION);
    plan.putArray("leaves").addAll(leaves.values().stream().map(n->n.<JsonNode>deepCopy()).toList());
    plan.set("nodes",ordered(base.at("/plan/nodes"),nodes));
    next.set("evidence",ordered(base.get("evidence"),evidence));
    ((ArrayNode)plan.get("valueMaps")).removeIf(m->!maps.contains(m.path("valueMapRef").asText()));
    require(maps.equals(RowModel.index(plan.get("valueMaps"),"valueMapRef").keySet()),SELECTION);
    var access=new RowCsvAccess.Command(null,0,null,open,checked);
    next=RowCsvAccess.revise(next,access,warnings);
    next.set("revision",base.get("revision"));
    if (base.equals(next)) return base.deepCopy();
    next.withObject("/plan").remove("change");
    return next.put("revision",Math.addExact(base.get("revision").intValue(),1));
  }

  // Preserve the wire order on confirmation, including the typed marker.
  private static ArrayNode ordered(JsonNode prior,Map<String,JsonNode> items) {
    if (RowModel.index(prior,"id").equals(items)) return prior.deepCopy();
    var array=JSON.createArrayNode();
    items.values().forEach(n->array.add(n.deepCopy()));
    return array;
  }

  // This is a provisional model for Semantic only. A retired option must not
  // become a HUMAN exclusion or silently select its neighbour.
  static ObjectNode provisional(ObjectNode base,JsonNode offers,int revision) {
    var next=base.deepCopy().put("revision",revision);
    var plan=next.withObject("plan");
    plan.remove("change");
    var fields=RowModel.index(plan.get("leaves"),"field");
    var removed=new HashSet<String>();
    for (var column:offers.get("columns")) {
      if (!column.path("catalogChanged").asBoolean() || !"VALUE".equals(column.get("use").asText())) continue;
      String field=base.at("/source/projection/header").get(column.get("ordinal").intValue()).asText();
      var leaf=(ObjectNode)fields.get(field);
      if (!"INCLUDE".equals(leaf.path("action").asText())) continue;
      var restricted=leaf.deepCopy().put("dataAccessLabel","RESTRICTED").put("accessReason",RowV2.RESTRICTED_REASON);
      boolean retained=false;
      for (var option:column.get("options")) retained|=restricted.equals(option.get("leaf"));
      if (!retained) removed.add(field);
    }
    if (removed.isEmpty()) return next;
    boolean changed;
    do {
      changed=false;
      for (var entry:fields.entrySet())
        if (!Collections.disjoint(removed,RowModel.strings(entry.getValue().path("dependsOn"))))
          changed|=removed.add(entry.getKey());
    } while (changed);
    var nodes=RowModel.index(plan.get("nodes"),"id");
    var keep=new HashSet<String>();
    var maps=new HashSet<String>();
    var proofs=new HashSet<>(List.of("file",RowCsvReaderBinding.MARKER));
    for (var entry:fields.entrySet()) {
      var leaf=(ObjectNode)entry.getValue();
      if (removed.contains(entry.getKey())) {
        leaf.removeAll().setAll(excluded(entry.getKey()).put("reason","Significato da verificare nel catalogo corrente."));
        continue;
      }
      proofs.addAll(RowModel.strings(leaf.path("evidenceRefs")));
      if (leaf.has("valueMapRef")) maps.add(leaf.get("valueMapRef").asText());
      var id=leaf.at("/target/node").asText();
      while (nodes.containsKey(id) && keep.add(id)) {
        proofs.addAll(RowModel.strings(nodes.get(id).path("evidenceRefs")));
        id=nodes.get(id).path("parent").asText();
      }
    }
    plan.withArray("nodes").removeIf(n->!keep.contains(n.get("id").asText()));
    plan.withArray("valueMaps").removeIf(m->!maps.contains(m.get("valueMapRef").asText()));
    next.withArray("evidence").removeIf(e->!proofs.contains(e.get("id").asText()));
    return next;
  }

  static ArrayNode carry(JsonNode offers,JsonNode previous,JsonNode previousOffers) {
    var kept=JSON.createArrayNode();
    for (var c:previous) {
      int i=c.get("ordinal").intValue();
      var col=offers.path("columns").path(i);
      var before=previousOffers.path("columns").path(i);
      if (!col.isObject() || !col.path("use").equals(before.get("use"))) continue;
      switch (c.get("action").asText()) {
        case "KEEP" -> { if (sameMeaning(col.at("/options/0"),before.at("/options/0"))) kept.add(c); }
        case "EXCLUDE" -> kept.add(c);
        default -> {
          var part=sameMeaning(col,before,c);
          if (part!=null) kept.add(((ObjectNode)c.deepCopy()).set("optionId",part.get("optionId")));
        }
      }
    }
    return kept;
  }

  // Only the route and reading are portable. Evidence and explanations concern the old file.
  private static ObjectNode reading(JsonNode option) {
    var leaf=option.required("leaf").<ObjectNode>deepCopy();
    leaf.remove(List.of("reason","evidenceRefs","accessReason","dataAccessLabel"));
    var nodes=option.required("nodes").<ArrayNode>deepCopy();
    for (var node:nodes) ((ObjectNode)node).remove(List.of("reason","evidenceRefs"));
    return leaf.set("nodes",nodes);
  }

  private static boolean sameRevision(CsvMeaningHistory.Plan previous,CsvMeaningHistory.Plan current,String id) {
    var before=previous.references().path(id);
    return !before.asText("").isBlank() && before.equals(current.references().get(id));
  }

  private static boolean sameTerms(CsvMeaningHistory.Plan previous,CsvMeaningHistory.Plan current,JsonNode option) {
    for (var id:CsvMeaningCatalog.references(option)) if (!sameRevision(previous,current,id)) return false;
    return true;
  }

  // Compare the actual selection, not offer IDs, assessment receipts or the old visibility at approval.
  static boolean sameSelection(CsvMeaningHistory.Plan previous,JsonNode choices,List<Integer> visible,
                               CsvMeaningHistory.Plan current,JsonNode columns) {
    var model=previous.basis();
    var proposed=current.basis();
    var row=previous.offers().required("rowClassRef").asText();
    if (!model.requiredAt("/source/projection/header").equals(proposed.requiredAt("/source/projection/header"))
        || !row.equals(current.offers().path("rowClassRef").asText()) || !sameRevision(previous,current,row)
        || !selectionPlan(model).equals(selectionPlan(proposed)) || choices.size()!=columns.size()) return false;
    for (int i=0;i<columns.size();i++) {
      var old=choices.required(i);
      var next=columns.required(i);
      if (old.required("ordinal").intValue()!=i || next.required("ordinal").intValue()!=i
          || !old.required("action").equals(next.get("action")) || visible.contains(i)!=next.path("open").asBoolean()) return false;
      var before=selected(previous.offers().required("columns").required(i),old);
      var after=selected(current.offers().required("columns").required(i),next);
      if (before==null) continue;
      if (!before.required("label").equals(after.get("label")) || !reading(before).equals(reading(after))) return false;
      if (!sameTerms(previous,current,before)) return false;
    }
    return true;
  }

  private static ObjectNode selectionPlan(JsonNode model) {
    ObjectNode plan=model.required("plan").deepCopy();
    plan.remove("change");
    for (var section:List.of("groups","nodes","leaves"))
      for (var item:plan.required(section))
        ((ObjectNode)item).remove(List.of("reason","evidenceRefs","accessReason","dataAccessLabel"));
    return plan;
  }

  static void published(ObjectNode review,CsvMeaningHistory.Plan current,JsonNode model,CsvMeaningHistory.Plan previous,
                        JsonNode choices,List<Integer> visible) {
    var header=model.at("/source/projection/header");
    var offers=current.offers();
    var earlier=previous.offers();
    var row=earlier.required("rowClassRef").asText();
    boolean sameRow=row.equals(offers.path("rowClassRef").asText()) && sameRevision(previous,current,row);
    var open=Set.copyOf(visible);
    var closed=new HashSet<String>();
    var leaves=RowModel.index(model.requiredAt("/plan/leaves"),"field");
    for (int i=0;i<header.size();i++) {
      var leaf=leaves.get(header.get(i).asText());
      if (RowV2.openable(leaf) && !open.contains(i)) closed.add(leaf.at("/target/propertyIri").asText());
    }
    var byName=new HashMap<String,JsonNode>();
    for (var choice:choices) {
      int i=choice.required("ordinal").intValue();
      byName.put(header.required(i).asText(),choice);
    }
    for (var column:review.required("columns")) {
      var view=(ObjectNode)column;
      var options=offers.required("columns").required(view.required("ordinal").intValue()).required("options");
      for (int j=0;j<options.size();j++) {
        var leaf=options.get(j).required("leaf");
        if (RowV2.openable(leaf) && closed.contains(leaf.at("/target/propertyIri").asText()))
          ((ObjectNode)view.required("options").required(j)).put("requiresReopening",true);
      }
      var choice=byName.get(view.required("title").asText());
      if (choice==null) continue;
      int i=choice.required("ordinal").intValue();
      boolean wasPublic=open.contains(i);
      view.put("wasPublic",wasPublic);
      if (view.has("refused")) continue;
      var old=earlier.required("columns").required(i);
      if (!old.get("use").equals(view.get("use"))) continue;
      var chosen=selected(old,choice);
      var suggestion=JSON.createObjectNode().put("action",choice.get("action").asText()).put("open",false);
      if (chosen!=null) {
        var meaning=reading(chosen);
        JsonNode match=null;
        if (sameRow && sameTerms(previous,current,chosen))
          for (var option:options) if (meaning.equals(reading(option))) {
            match=option;
            break;
          }
        if (match==null) {
          if (!view.hasNonNull("choice")) view.set("previousLabel",chosen.get("label"));
          continue;
        }
        if ("SELECT".equals(choice.get("action").asText())) suggestion.set("optionId",match.get("optionId"));
        suggestion.put("open",wasPublic && RowV2.openable(match.get("leaf")));
      }
      view.set("published",suggestion);
    }
  }

  static ObjectNode review(JsonNode basis,JsonNode offers,JsonNode choices,boolean settled,JsonNode warnings) {
    return review(basis,offers,choices,settled,warnings,Map.of(),basis,JSON.createArrayNode());
  }

  /** Where each proposal puts its column: the page needs it to say what will be read together before any check. */
  static void places(ObjectNode review,JsonNode offers) {
    var nodes=new LinkedHashMap<String,JsonNode>();
    for (int i=0;i<offers.get("columns").size();i++) {
      var parts=offers.at("/columns/"+i+"/options");
      for (int j=0;j<parts.size();j++) {
        var leaf=parts.get(j).get("leaf");
        var option=(ObjectNode)review.at("/columns/"+i+"/options/"+j);
        option.set("node",leaf.at("/target/node"));
        var inputs=new LinkedHashSet<>(RowModel.strings(leaf.path("dependsOn")));
        for (var input:leaf.at("/constructor/inputs")) inputs.add(input.path("fieldName").asText());
        option.set("inputs",JSON.valueToTree(inputs));
        for (var node:parts.get(j).get("nodes")) nodes.computeIfAbsent(node.get("id").asText(),id->{
          var place=JSON.createObjectNode().put("id",id).put("parent",node.get("parent").asText());
          var path=place.putArray("path");
          // recordGroup: a link to another row of the file also needs the key of that row.
          for (var step:node.get("path")) path.add(((ObjectNode)step).deepCopy().retain("propertyIri","key","recordGroup"));
          return place;
        });
      }
    }
    review.putArray("nodes").addAll(nodes.values());
  }

  // Two options that differ only in the element described ask Semantic the same question.
  private static JsonNode question(JsonNode leaf) {
    var proposal=leaf.path("codelist").deepCopy();
    if (proposal.path("target") instanceof ObjectNode target) target.remove("node");
    return proposal;
  }

  /** The verified basis holds rules, so the proposals come from the plan sent to verification. Summaries belong
   * to the same revision. An option that revision did not compare has null counts. */
  static ObjectNode review(JsonNode basis,JsonNode offers,JsonNode choices,boolean settled,JsonNode warnings,
                           Map<Integer,JsonNode> refused,JsonNode proposed,JsonNode summaries) {
    var asked=RowModel.index(proposed.at("/plan/leaves"),"field");
    var compared=RowModel.index(summaries,"field");
    var result=JSON.createObjectNode().put("contract","ouf.csv-meaning-review.v1")
        .put("total",offers.get("columns").size()).put("confirmed",choices.size()).put("settled",settled);
    var columns=result.putArray("columns");
    var selected=new HashMap<Integer,JsonNode>();
    for (var c:choices) selected.put(c.get("ordinal").intValue(),((ObjectNode)c).deepCopy().without("ordinal"));
    for (var col:offers.get("columns")) {
      int i=col.get("ordinal").intValue();
      var view=columns.addObject();
      for (var key:List.of("ordinal","use","state","complete")) view.set(key,col.get(key));
      if (col.path("catalogChanged").asBoolean()) view.put("catalogChanged",true);
      if (refused.containsKey(i)) view.set("refused",refused.get(i));
      view.set("title",basis.at("/source/projection/header").get(i));
      view.set("choice",selected.get(i));
      var options=view.putArray("options");
      for (var part:col.get("options")) {
        var out=options.addObject();
        for (var key:List.of("optionId","label","definition","path","reasons")) out.set(key,part.get(key));
        var leaf=part.get("leaf");
        out.set("reader",leaf.get("reader"));
        out.set("propertyIri",leaf.at("/target/propertyIri"));
        out.put("openable",RowV2.openable(leaf));
        out.put("describesRecord","VALUE".equals(col.path("use").asText())
            && "record".equals(leaf.at("/target/node").asText())
            && !"METADATA".equals(leaf.at("/target/role").asText()));
        out.put("vocabulary",leaf.at("/codelist/target/schemeIri").asText(
            leaf.at("/codelist/schemeIri").asText(leaf.path("valueMapRef").asText(null))));
        if (leaf.has("codelist")) {
          var field=leaf.get("field").asText();
          var summary=compared.get(field);
          out.set("counts",summary!=null && asked.containsKey(field) && question(leaf).equals(question(asked.get(field)))
              ?((ObjectNode)summary).deepCopy().retain("rows","distinct"):null);
        }
      }
    }
    return result.setAll((ObjectNode)JSON.valueToTree(Conflict.report(conflicts(basis,offers,choices,warnings))));
  }
}
