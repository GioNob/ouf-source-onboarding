package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.CodelistProfiles.V2;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import ouf.codelist.bounds.CellBounds;

/** CSV only. The pin owns the clock, Semantic owns index selection and resolution. */
final class CodelistCsvV2 {
  static final String PROPOSAL="ouf.codelist.proposal.v2", PUBLISHED="ouf.codelist.rule.v2";
  static final String PROPOSAL3="ouf.codelist.proposal.v3", PUBLISHED3="ouf.codelist.rule.v3";

  static boolean third(JsonNode value) {
    return value!=null && value.path("contract").asText().endsWith(".v3");
  }
  static boolean proposalContract(JsonNode value) {
    return (third(value)?PROPOSAL3:PROPOSAL).equals(value.path("contract").textValue());
  }
  static boolean published(String contract) { return PUBLISHED.equals(contract) || PUBLISHED3.equals(contract); }
  static RowSchema schema(JsonNode value) { return third(value)?RowSchema.CodesV3.V3:RowSchema.CodesV2.V2; }
  private static String summaryContract(JsonNode value) {
    return third(value)?"ouf.codelist.summary.v3":"ouf.codelist.summary.v2";
  }
  // Verdicts of Semantic on the values themselves. Any other reason says nothing about the column.
  private static final Set<String> CONCLUSIVE=
      Set.of("INCOMPATIBLE","AMBIGUOUS_SCHEME","INSUFFICIENT_SUPPORT","DIVERGENT_IRIS","LIMIT");
  private static final Set<String> LOCAL=Set.of("ORIGINAL_LIMIT","DISTINCT_LIMIT","EVIDENCE_LIMIT",
      "PAGE_LIMIT","DATE_NOT_RECOGNIZED","CODELIST_COVERAGE");
  private static final int MAX_DISTINCT=8192, MAX_EVIDENCE_BYTES=16*1024*1024;

  static ObjectNode selection(JsonNode args,boolean enabled) {
    require(enabled,"CODELIST_VERSION_UNSUPPORTED");
    var profile=CodelistProfiles.version(args);
    CodelistProfiles.requireVersion(args,profile);
    require(args.path("sourceCurrent").isBoolean(),"CODELIST_DATE");
    var choice=JSON.createObjectNode().put("sourceCurrent",args.get("sourceCurrent").booleanValue());
    choice.putArray("extensions").add(profile);
    if (args.has("confirmedDateField")) {
      RowSchema.CodesV2.V2.part("field",args.get("confirmedDateField"));
      choice.set("confirmedDateField",args.get("confirmedDateField"));
    }
    return choice;
  }

  // The caller names no profile: take the newest one enabled here. The reference date comes with each proposal.
  static ObjectNode selection(String profile) {
    var choice=JSON.createObjectNode();
    choice.putArray("extensions").add(profile);
    return choice;
  }

  static void identity(JsonNode rule) {
    // Single authority boundary for any future governed identity decision.
    require(!rule.has("identityPolicy"),"CODELIST_AUTHORITY");
  }

  // Local revision metadata only. Semantic may use fewer fields than the sender proposed.
  static ObjectNode proposals(JsonNode basis) {
    var saved=JSON.createObjectNode();
    for (var leaf:basis.at("/plan/leaves")) if (leaf.has("codelist")) {
      var entry=saved.putObject(leaf.required("field").asText());
      entry.set("proposal",leaf.required("codelist").deepCopy());
      entry.set("dependsOn",leaf.required("dependsOn").deepCopy());
    }
    return saved;
  }

  static CodelistPractice.Abstention pending(JsonNode p,String reason) {
    var summary=JSON.createObjectNode().put("contract",summaryContract(p))
        .put("status",LOCAL.contains(reason)?"ABSTAINED":"UNVERIFIED").put("reason",reason);
    if (p!=null && p.path("field").isTextual()) summary.set("field",p.get("field"));
    describe(summary);
    return new CodelistPractice.Abstention(summary);
  }

  // The transport adds prose to the closed profile. Never forward the peer's text.
  static void describe(ObjectNode out) {
    boolean third=out.path("contract").asText().endsWith(".v3");
    for (String group:List.of("rows","distinct")) if (!out.has(group)) {
      var counts=out.putObject(group);
      for (String key:third?List.of("total","positive","negative","doubt","missing")
          :List.of("total","matched","unmatched","missing","ambiguous","conflicting","outOfPeriod")) counts.put(key,0);
    }
    var r=out.get("rows");
    out.put("route","Valori distinti esaminati: "+out.at("/distinct/total")+".")
        .put("meaning","Righe esaminate: "+r.get("total")+".")
        .put("explanation",third?"Abbinamenti: "+r.get("positive")+". Senza corrispondenza: "+r.get("negative")
            +". Dubbi: "+r.get("doubt")+". Mancanti: "+r.get("missing")+"."
            :"Abbinamenti: "+r.get("matched")+". Senza corrispondenza: "+r.get("unmatched")+". Mancanti: "+r.get("missing")+".");
  }

  static void date(JsonNode pin,JsonNode validity,Map<String,JsonNode> leaves,JsonNode columns) {
    if (validity.has("field")) {
      String name=validity.get("field").asText();
      var leaf=leaves.get(name);
      if ((pin.has("sourceCurrent") && !validity.get("field").equals(pin.get("confirmedDateField"))) || leaf==null
          || !"INCLUDE".equals(leaf.path("action").textValue()) || !columns.path(name).isArray())
        throw pending(validity,"DATE_CONFIRMATION_REQUIRED");
      for (var raw:columns.get(name))
        if (CodelistIndexV2.date(raw.textValue())!=null) return;
      throw pending(validity,"DATE_NOT_RECOGNIZED");
    }
    // Without a choice at opening, the person answers in the conversation and reviews the date in THS.
    if (!pin.has("sourceCurrent")) {
      if (validity.has("date") || pin.required("observedDate").equals(validity.get("observedDate"))) return;
      throw pending(validity,"DATE_CONFIRMATION_REQUIRED");
    }
    if (pin.has("confirmedDateField") || !pin.path("sourceCurrent").booleanValue()
        || !validity.path("sourceCurrent").booleanValue() || !pin.required("observedDate").equals(validity.get("observedDate")))
      throw pending(validity,"DATE_CONFIRMATION_REQUIRED");
  }

  private static Set<String> inputs(JsonNode p) {
    schema(p).proposal(p);
    var names=new LinkedHashSet<>(RowModel.index(p.get("fields"),"field").keySet());
    var optional=RowModel.strings(p.get("ignoreEmpty"));
    require(names.containsAll(optional) && !optional.contains(p.get("field").asText()),"INPUT_DEPENDENCY");
    var date=p.at("/validity/field");
    if (date.isTextual()) require(names.add(date.asText()),"INPUT_DEPENDENCY");
    return names;
  }

  private static void dependencies(JsonNode rule) {
    var names=new HashSet<String>();
    for (var route:rule.required("routes")) names.add(route.required("field").asText());
    require(names.remove(rule.required("field").asText())
        && names.containsAll(RowModel.strings(rule.at("/combination/ignoreEmpty"))),"INPUT_DEPENDENCY");
    var date=rule.at("/validity/field");
    if (date.isTextual()) require(!date.equals(rule.get("field")) && names.add(date.asText()),"INPUT_DEPENDENCY");
    require(names.equals(RowModel.strings(rule.required("dependsOn"))) && names.size()==rule.get("dependsOn").size(),
        "INPUT_DEPENDENCY");
  }

  static void descendant(JsonNode p,JsonNode rule) {
    identity(rule);
    inputs(p);
    require(third(p)==rule.has("engineHash"),"CODELIST_PIN");
    dependencies(rule);
    var target=p.required("target").<ObjectNode>deepCopy();
    target.set("schemeIri",rule.requiredAt("/target/schemeIri"));
    require(p.get("field").equals(rule.get("field")) && target.equals(rule.get("target"))
        && p.get("validity").equals(rule.get("validity"))
        && RowModel.strings(p.get("ignoreEmpty")).containsAll(RowModel.strings(rule.at("/combination/ignoreEmpty"))),
        "CODELIST_PIN");
    var fields=RowModel.index(p.get("fields"),"field");
    for (var route:rule.required("routes")) {
      var field=fields.get(route.required("field").asText());
      require(field!=null && field.get("placeholders").equals(route.get("placeholders"))
          && (!"LABEL".equals(route.path("criterion").textValue()) || p.get("labelPolicy").equals(route.get("labelPolicy"))),
          "CODELIST_PIN");
    }
  }

  // The compact release has no vocabulary list. Resolve the selected scheme against that exact release.
  static void admitted(JsonNode pin,JsonNode rule,RowSemantic semantic,Runnable authority) {
    require(pin.requiredAt("/catalog/publicationSetId").equals(rule.get("publicationSetId"))
        && pin.required("generation").equals(rule.get("generation")),"CODELIST_PIN");
    var request=JSON.createObjectNode();
    request.set("catalog",pin.get("catalog"));
    request.set("generation",pin.get("generation"));
    var scheme=rule.requiredAt("/target/schemeIri");
    request.putArray("terms").add(scheme);
    authority.run();
    var reply=semantic.terms(pin.required("tenant").asText(),request);
    authority.run();
    var term=reply.at("/terms/0");
    require(reply.size()==3 && pin.get("catalog").equals(reply.get("catalog"))
        && pin.get("generation").equals(reply.get("generation")) && reply.path("terms").isArray()
        && reply.get("terms").size()==1 && term.size()==5 && scheme.equals(term.get("semanticId"))
        && "VOCABULARY".equals(term.path("artifactType").textValue()) && rule.get("revisionId").equals(term.get("revisionId"))
        && rule.get("publicationSetId").equals(term.get("publicationSetId"))
        && term.path("semanticVersion").isTextual() && !term.get("semanticVersion").asText().isBlank(),"CODELIST_PIN");
  }

  /** A part of an original that the v3 evidence cannot carry whole. The cell keeps its weight among the
   * rows without a match and never becomes a match: the beginning, when it alone has more letters and digits
   * than a search key admits, otherwise its longest run without any. The lot reads the whole original. */
  static String excerpt(String original) {
    String start=original.substring(0,original.offsetByCodePoints(0,CellBounds.ORIGINAL));
    String letters=start.replaceAll("[^\\p{L}\\p{N}]+","");
    if (letters.codePointCount(0,letters.length())>512) return start;
    String run="";
    for (String part:start.split("[\\p{L}\\p{N}]+")) if (part.length()>run.length()) run=part;
    return run;
  }

  static ObjectNode collect(ObjectNode context,JsonNode p,JsonNode columns,long rows) {
    require(rows>0 && rows<=CsvLimits.ROWS,"CODELIST_COVERAGE");
    var names=inputs(p);
    for (String name:names) require(columns.path(name).isArray() && columns.get(name).size()==rows,"CODELIST_COVERAGE");
    var evidence=JSON.createObjectNode();
    evidence.set("context",context);
    var observations=evidence.putArray("observations");
    var distinct=new LinkedHashMap<ArrayNode,Integer>();
    int bytes=canonical(evidence).getBytes(StandardCharsets.UTF_8).length;
    int width=27+Math.max(5,Long.toString(rows).length());
    for (int i=0;i<rows;i++) {
      var input=JSON.createArrayNode();
      for (String name:names) {
        var raw=columns.get(name).get(i);
        require(raw.isNull() || raw.isTextual(),"CODELIST_COVERAGE");
        if (CellBounds.oversize(raw.textValue())) {
          if (!third(p)) throw pending(p,"ORIGINAL_LIMIT");
          raw=JSON.getNodeFactory().textNode(excerpt(raw.textValue()));
        }
        input.addObject().put("field",name).set("original",raw);
      }
      if (distinct.merge(input,1,Math::addExact)==1) {
        if (distinct.size()>MAX_DISTINCT) throw pending(p,"DISTINCT_LIMIT");
        // Upper bound including the wrapper, frequency and separator.
        bytes+=canonical(input).getBytes(StandardCharsets.UTF_8).length+width;
        if (bytes>MAX_EVIDENCE_BYTES) throw pending(p,"EVIDENCE_LIMIT");
      }
    }
    distinct.forEach((tuple,n)->observations.addObject().put("frequency",n).set("input",tuple));
    schema(p).part("evidence",evidence);
    return evidence;
  }

  static ObjectNode summary(JsonNode receipt) {
    schema(receipt).part("receipt",receipt);
    var out=JSON.createObjectNode().put("contract",summaryContract(receipt));
    for (String key:List.of("field","status","rows","distinct")) out.set(key,receipt.required(key).deepCopy());
    var rows=receipt.get("rows");
    var distinct=receipt.get("distinct");
    for (var counts:List.of(rows,distinct)) {
      if (third(receipt)) {
        long positive=counts.required("positive").longValue();
        long rest=counts.required("negative").longValue()+counts.required("doubt").longValue();
        require(counts.required("total").longValue()==positive+rest+counts.required("missing").longValue()
            && (positive==0?"INCOMPATIBLE":rest==0?"VERIFIED":"VERIFIED_PARTIAL").equals(receipt.get("status").asText()),
            "CODELIST_COVERAGE");
        continue;
      }
      long matched=counts.get("matched").longValue(), unmatched=counts.get("unmatched").longValue();
      require(counts.get("total").longValue()==matched+unmatched+counts.get("missing").longValue()
          && counts.get("ambiguous").longValue()+counts.get("conflicting").longValue()+counts.get("outOfPeriod").longValue()<=unmatched
          && (matched==0?"INCOMPATIBLE":unmatched==0?"VERIFIED":"VERIFIED_PARTIAL").equals(receipt.get("status").asText()),
          "CODELIST_COVERAGE");
    }
    distinct.fields().forEachRemaining(entry->{
      long n=entry.getValue().longValue(),m=rows.get(entry.getKey()).longValue();
      require(n<=m && (n==0)==(m==0),"CODELIST_COVERAGE");
    });
    if ("INCOMPATIBLE".equals(out.path("status").asText())) out.put("status","ABSTAINED").put("reason","INCOMPATIBLE");
    describe(out);
    return out;
  }

  private static void coverage(JsonNode p,JsonNode evidence,JsonNode counts) {
    var items=evidence.required("observations");
    long[] prefix=new long[items.size()+1];
    int index=0;
    for (var item:items) prefix[++index]=item.required("frequency").longValue();
    Arrays.sort(prefix,1,prefix.length);
    for (int i=1;i<prefix.length;i++) prefix[i]=Math.addExact(prefix[i-1],prefix[i]);
    long total=prefix[items.size()];
    require(items.size()==counts.at("/distinct/total").longValue() && total==counts.at("/rows/total").longValue(),"CODELIST_COVERAGE");
    // The lightest and heaviest n tuples bound every category, including unmatched subsets.
    for (String key:third(p)?List.of("positive","negative","doubt","missing")
        :List.of("matched","unmatched","missing","ambiguous","conflicting","outOfPeriod")) {
      int n=counts.get("distinct").required(key).intValue();
      long rows=counts.get("rows").required(key).longValue();
      require(n>=0 && n<=items.size() && rows>=prefix[n] && rows<=total-prefix[items.size()-n],"CODELIST_COVERAGE");
    }
  }

  static void validate(JsonNode p,JsonNode evidence,JsonNode receipt,JsonNode published) {
    require(proposalContract(p) && third(p)==third(receipt) && (published==null || third(p)==third(published)),
        "CODELIST_VERSION_UNSUPPORTED");
    var counts=summary(receipt);
    require(hash(evidence).equals(receipt.get("evidenceHash").textValue())
        && receipt.get("field").equals(p.required("field")),"CODELIST_EVIDENCE");
    evidence.required("context").fields().forEachRemaining(e->require(e.getValue().equals(receipt.get(e.getKey())),"CODELIST_PIN"));
    coverage(p,evidence,counts);
    if ("INCOMPATIBLE".equals(receipt.path("status").asText())) {
      require(published==null,"CODELIST_ABSTENTION");
      return;
    }
    require(published!=null,"CODELIST_PIN");
    schema(p).part("published",published);
    var rule=published.get("rule");
    descendant(p,rule);
    require(hash(rule).equals(published.get("ruleHash").asText())
        && hash(receipt).equals(published.at("/verification/receiptHash").asText())
        && receipt.get("assessmentRef").equals(published.at("/verification/assessmentRef"))
        && receipt.get("ruleHash").equals(published.get("ruleHash"))
        && receipt.get("generation").equals(rule.get("generation"))
        && receipt.get("indexHash").equals(rule.get("indexHash")),"CODELIST_PIN");
  }

  static void response(JsonNode proposal,JsonNode evidence,JsonNode reply) {
    CodelistProfiles.requireVersion(reply,third(proposal)?CodelistProfiles.V3:V2);
    var message=reply.required("summary");
    require(summaryContract(proposal).equals(message.path("contract").textValue())
        && (!message.has("field") || proposal.get("field").equals(message.get("field"))),"CODELIST_ABSTENTION");
    var published=reply.get("published");
    var receipt=reply.get("receipt");
    require(reply.size()==2+(published==null?0:1)+(receipt==null?0:1),"CODELIST_PIN");
    if (receipt!=null) {
      validate(proposal,evidence,receipt,published);
      for (String key:List.of("rows","distinct"))
        require(receipt.get(key).equals(message.get(key)),"CODELIST_COVERAGE");
    }
    if (published!=null) {
      if (third(proposal)) {
        ObjectNode core=message.deepCopy();
        core.remove(List.of("route","meaning","explanation"));
        RowSchema.CodesV3.V3.part("summary",core);
      }
      require(receipt!=null && receipt.get("status").equals(message.get("status")) && !message.has("reason"),"CODELIST_PIN");
      return;
    }
    if (third(proposal) && receipt!=null) require("INCOMPATIBLE".equals(receipt.path("status").asText()),"CODELIST_PIN");
    var reason=message.path("reason").asText("");
    require("ABSTAINED".equals(message.path("status").textValue()) && reason.matches("[A-Z][A-Z0-9_]{0,63}"),
        "CODELIST_ABSTENTION");
    // Never echo free text, unknown keys or the peer's copy of a field name.
    String code=CONCLUSIVE.contains(reason)?reason:"CODELIST_ABSTENTION";
    var safe=pending(proposal,code).summary.put("status","ABSTAINED");
    if (receipt!=null) for (String key:List.of("rows","distinct")) safe.set(key,receipt.required(key).deepCopy());
    if (third(proposal)) {
      if (receipt==null && (message.has("rows") || message.has("distinct"))) {
        for (String key:List.of("rows","distinct")) {
          var c=message.required(key);
          RowSchema.CodesV3.V3.part("counts",c);
          require(c.path("positive").asLong()==0 && c.path("total").asLong()==c.path("negative").asLong()
              +c.path("doubt").asLong()+c.path("missing").asLong(),"CODELIST_COVERAGE");
          safe.set(key,c);
        }
        coverage(proposal,evidence,safe);
      }
    }
    describe(safe);
    throw new CodelistPractice.Abstention(safe);
  }

  static ObjectNode descriptor(JsonNode rule) {
    var suffix="@"+rule.required("publicationSetId").asText();
    require(rule.required("valueMapRef").asText().endsWith(suffix),"CODELIST_PIN");
    var map=JSON.createObjectNode().put("targetVocabulary",rule.at("/target/schemeIri").asText()+suffix);
    for (String key:List.of("valueMapRef","revisionId")) map.set(key,rule.required(key));
    var def=map.putObject("definition").put("kind","INDEX_REF");
    def.set("targetVocabulary",map.get("targetVocabulary"));
    for (String key:List.of("indexHash","indexRef")) def.set(key,rule.required(key));
    map.put("definitionSha256",hash(def).substring(7));
    RowSchema.Codes.MODEL.part("valueMap",map);
    return map;
  }

  static void binding(JsonNode leaf,JsonNode map,JsonNode publication) {
    var c=leaf.required("codelist");
    (c.has("approval")?RowSchema.CodesV2.BUNDLE:RowSchema.CodesV2.MODEL).descriptor(c);
    var rule=c.get("rule");
    identity(rule);
    dependencies(rule);
    require(hash(rule).equals(c.get("ruleHash").textValue()) && descriptor(rule).equals(map)
        && publication.equals(rule.get("publicationSetId")) && rule.get("valueMapRef").equals(leaf.get("valueMapRef"))
        && "VALUE_MAP_V2".equals(leaf.path("reader").asText()),"CODELIST_PIN");
    target(leaf,rule);
  }

  static void target(JsonNode leaf,JsonNode rule) {
    require("INCLUDE".equals(leaf.path("action").asText()) && "CONCEPT".equals(leaf.at("/target/role").asText())
        && rule.required("field").equals(leaf.get("field"))
        && (!rule.has("dependsOn") || rule.get("dependsOn").equals(leaf.get("dependsOn")))
        && rule.at("/target/propertyIri").equals(leaf.at("/target/propertyIri"))
        && rule.at("/target/node").equals(leaf.at("/target/node")),"CODELIST_PIN");
  }

  static boolean unrecognized(JsonNode summary) {
    return "ABSTAINED".equals(summary.path("status").textValue()) && (CONCLUSIVE.contains(summary.path("reason").asText())
        || LOCAL.contains(summary.path("reason").asText()));
  }

  /** One pass over every column with a vocabulary. The refusals leave together, in plan order. An unavailable
   * service interrupts the pass instead: it is a wait, and a partial list would look complete. */
  static ArrayNode verify(ObjectNode basis,JsonNode pin,JsonNode columns,RowSemantic semantic,
                          Runnable authority,CodelistPractice.Readers readers) {
    require(CodelistProfiles.enabled(semantic,pin),"CODELIST_VERSION_UNSUPPORTED");
    var profile=CodelistProfiles.version(pin);
    CodelistProfiles.requireVersion(pin,profile);
    var source=basis.required("source");
    require("CSV".equals(source.path("mode").textValue()) && hash(source).equals(pin.path("profileHash").textValue())
        && pin.required("catalog").equals(basis.get("catalog")) && pin.required("tenant").equals(basis.get("tenant"))
        && pin.required("sourceId").equals(source.get("sourceId")),"CODELIST_PIN");
    var leaves=RowModel.index(basis.at("/plan/leaves"),"field");
    var maps=(ArrayNode)basis.requiredAt("/plan/valueMaps");
    var known=RowModel.index(maps,"valueMapRef");
    // Reject a mixed revision before sending even its first column.
    for (var item:leaves.values()) if (item.has("codelist")) {
      require((CodelistProfiles.third(pin)?PROPOSAL3:PROPOSAL).equals(item.at("/codelist/contract").textValue()),"CODELIST_VERSION_UNSUPPORTED");
      identity(item.get("codelist"));
    }
    var receipts=JSON.createArrayNode();
    var refused=new ArrayList<ObjectNode>();
    boolean local=false;
    for (var item:leaves.values()) if (item.has("codelist")) {
      try { receipts.add(column((ObjectNode)item,basis,pin,columns,semantic,authority,readers,leaves,maps,known)); }
      catch (CodelistPractice.Abstention refusal) {
        if (LOCAL.contains(refusal.summary.path("reason").asText())) {
          original((ObjectNode)item);
          local=true;
        }
        else refused.add(refusal.summary);
      }
    }
    if (!refused.isEmpty()) throw new CodelistPractice.Abstention(refused);
    require(local || !receipts.isEmpty(),"CODELIST_PIN");
    return receipts;
  }

  // Keep the original value in the draft submitted for semantic and human review.
  private static void original(ObjectNode leaf) {
    leaf.remove("codelist");
    leaf.put("reader","IDENTITY").withObject("/target").put("role","PROPERTY");
    leaf.putArray("dependsOn");
  }

  private static JsonNode column(ObjectNode leaf,ObjectNode basis,JsonNode pin,JsonNode columns,RowSemantic semantic,
                                 Runnable authority,CodelistPractice.Readers readers,Map<String,JsonNode> leaves,
                                 ArrayNode maps,Map<String,JsonNode> known) {
    var profile=CodelistProfiles.version(pin);
    var source=basis.required("source");
    var practice=UUID.fromString(pin.required("practiceRef").asText());
    var p=leaf.required("codelist");
    require(!leaf.has("valueMapRef") && !leaf.has("constructor")
        && !leaf.has("nativeList") && !leaf.has("transformations") && "VALUE_MAP_V2".equals(leaf.path("reader").asText()),
        "CODELIST_PIN");
    target(leaf,p);
    if (p.path("fields").size()>32) throw pending(p,"FIELD_LIMIT");
    for (String name:inputs(p))
      require(leaves.containsKey(name) && "INCLUDE".equals(leaves.get(name).path("action").asText()),"INPUT_DEPENDENCY");
    var validity=p.get("validity");
    var period=CodelistIndexV2.readPeriod(validity);
    require(period!=null && (period.from()==null || !period.from().equals(period.until())),"CODELIST_DATE");
    try { date(pin,validity,leaves,columns); }
    catch (CodelistPractice.Abstention failure) { throw pending(p,failure.summary.get("reason").asText()); }
    authority.run();
    var key=CodelistEvidence.context(basis,practice,pin.required("version").intValue(),pin.required("generation"),p.get("field").asText());
    key.put("contract",profile).put("basis","CSV_FILE");
    key.set("observedDate",pin.required("observedDate"));
    key.put("sourceCurrent",pin.has("sourceCurrent")?pin.get("sourceCurrent").booleanValue():validity.has("observedDate"));
    var context=key.deepCopy().retain("tenant","sourceId","practiceRef","analysisId","revision","profileHash",
        "pinVersion","catalogHash","generation","basis","sourceCurrent","observedDate");
    context.put("evidenceRef","urn:ouf:csv:"+hash(JSON.createArrayNode().add(key).add(p)).substring(7));
    var evidence=collect(context,p,columns,source.at("/observed/rowCount").longValue());
    var request=JSON.createObjectNode().put("contract",profile);
    request.putArray("extensions").add(profile);
    for (String k:List.of("profileId","profileVersion")) request.set(k,source.required("unitProfileRef").required(k));
    request.set("sourceId",source.get("sourceId"));
    request.set("proposal",p);
    if (readers!=null) {
      request.set("practiceRef",context.get("practiceRef"));
      request.set("analysisId",context.get("analysisId"));
      request.put("batchId",readers.batch()).put("expectedRevision",readers.revision());
      RowCsvReaderBinding.check(request,practice,readers.batch(),readers.analysis(),readers.revision());
    }
    var tenant=key.get("tenant").asText();
    var digest=hash(evidence);
    var checkpoint=semantic.checkpoint(key,p,false,pin.get("observedDate").asText());
    require(checkpoint.offset()<=evidence.get("observations").size(),"CODELIST_PAGE");
    checkpoint.advance(evidence,digest,checkpoint.offset(),"VERIFYING");
    ObjectNode reply;
    try {
      reply=CodelistEvidence.exchange(tenant,request,evidence,digest,checkpoint,semantic,authority);
      authority.run();
      response(p,evidence,reply);
    } catch (it.comune.trieste.ouf.onboarding.domain.DomainFailure failure) {
      if (!"CODELIST_EXCHANGE_REJECTED".equals(failure.code())
          || !"CODELIST_COVERAGE".equals(RowRefusal.of(failure,false).code())) throw failure;
      authority.run();
      checkpoint.advance(evidence,digest,checkpoint.offset(),"ABSTAINED");
      throw pending(p,"CODELIST_COVERAGE");
    } catch (CodelistPractice.Abstention refusal) {
      checkpoint.advance(evidence,digest,checkpoint.offset(),"ABSTAINED");
      throw refusal;
    } catch (IllegalArgumentException invalid) {
      if (!"CODELIST_COVERAGE".equals(invalid.getMessage())) throw invalid;
      checkpoint.advance(evidence,digest,checkpoint.offset(),"ABSTAINED");
      throw pending(p,"CODELIST_COVERAGE");
    }
    var receipt=reply.required("receipt");
    ObjectNode published=reply.required("published").deepCopy();
    var rule=published.required("rule");
    admitted(pin,rule,semantic,authority);
    var map=descriptor(rule);
    published.set("evidenceRef",receipt.required("evidenceRef"));
    leaf.set("dependsOn",rule.required("dependsOn"));
    leaf.set("codelist",published);
    leaf.set("valueMapRef",map.get("valueMapRef"));
    binding(leaf,map,basis.at("/catalog/publicationSetId"));
    var old=known.putIfAbsent(map.get("valueMapRef").asText(),map);
    if (old==null) maps.add(map);
    else require(old.equals(map),"CODELIST_PIN");
    checkpoint.advance(evidence,digest,checkpoint.offset(),"VERIFIED");
    return receipt;
  }
}
