package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Real candidates and grants for the ouf.codelist.v3 agreement with Ingestion and UDP. The other two
 * modules keep a copy of src/test/resources/csv-agreement-v3 and run their own checks on it.
 * Synthetic data only. Rebuild with -Dcsv.agreement.write=true, then copy the folder.
 */
class CsvAgreementV3Test {
  static final Path ROOT=Path.of("src/test/resources/csv-agreement-v3");
  private static final String DAY="2024-06-01", RELEASE="10000000-0000-4000-8000-000000000001";
  private static final Instant NOW=Instant.parse("2026-01-01T00:00:00Z"), READ=Instant.parse("2099-01-01T00:00:00Z");
  private static final String[] KEYS={" 007 ","7","3","4","5","6","8","9","10","11"};
  private static final Map<String,String[]> CELLS=Map.of(
      "voce",new String[]{"L'Isola","Isloa","  CITTÀ\t  ALTA ","High","Prima","","L’ISOLA","Citt. Alta","  ","L'Isola"},
      "categoria",new String[]{"Citt. Alta","L'Isola","","L’ISOLA","Isloa","High","Prima","L'Isola","High"," "},
      "titolo",new String[]{"Uno"," Due ","Tre","","Cinque","Sei","Sette","Otto","  ","Città Alta"},
      "sede",new String[]{"Nord","Sud","Nord","","Est","Ovest","Sud","Est"," ","Nord"},
      "posti",new String[]{"12","-3",""," 5 ","+4","0","2147483647","99999999999"," ","-0"},
      "importo",new String[]{"1,50","0","","-2,0"," 3,25 ","+4","1000000,1","5"," ","0,10"},
      "giorno",new String[]{"2024-06-01","2020-02-29","2000-01-01","","2024-06-01","1999-01-01","2010-05-05","2024-06-01"," ","2024-02-29"},
      "avvio",new String[]{"01/02/2024","29/02/2020","","31/12/1999","01/01/2000"," 05/05/2010 ","02/02/2022","03/03/2023"," ","04/04/2024"},
      "nota",new String[]{"a","","c","d","e","f","g","h"," ","l"});
  // The second column never has a day after the 12th: the person settles it, the loading reads it the same way.
  private static final Map<String,String[]> ITALIAN=Map.of(
      "scadenza",new String[]{"22/10/1999","03/04/2026",""," 29/02/2024 ","31/12/9999","01/01/0001","05/06/2026","22/10/1999"," ","30/04/2025"},
      "chiusura",new String[]{"03-04-2026","","05-06-2026","01-01-2026"," 12-11-2025 ","02-01-2026","03-01-2026"," ","03-04-2026","10-09-2025"});

  // Three hundred rows and the default rule: each column has two unreadable cells and three cells already empty.
  private int many=300;
  private static final RowCsvReaderProofs.PartialRule RULE=new RowCsvReaderProofs.PartialRule(990,100);
  private static final Map<String,String[]> UNREADABLE=new LinkedHashMap<>();
  static {
    UNREADABLE.put("posti",new String[]{"n.d.","da verificare"});
    UNREADABLE.put("giorno",new String[]{"2024-02-30","n.d."});
    UNREADABLE.put("scadenza",new String[]{"31/02/2026","da definire"});
    UNREADABLE.put("chiusura",new String[]{"00-00-0000","-"});
    UNREADABLE.put("avvio",new String[]{"00/00/0000","n.d."});
  }

  /** The cell of the long file. Row 150 is unreadable in every column, row 151 is empty in every column. */
  private static String partial(String name,int n) {
    if ("id_sede".equals(name)) return n<KEYS.length?KEYS[n]:String.valueOf(1000+n);
    var bad=UNREADABLE.get(name);
    if (bad==null) return CELLS.get(name)[n%KEYS.length];
    int column=new ArrayList<>(UNREADABLE.keySet()).indexOf(name);
    if (n==20+column) return bad[0];
    if (n==150) return bad[1];
    if (n==30+column || n==151) return "";
    if (n==40+column) return " ";
    var day=java.time.LocalDate.of(2000,1,1).plusDays(31L*(n%1000));
    return "posti".equals(name)?String.valueOf(n-20):day.format(java.time.format.DateTimeFormatter.ofPattern(
        "giorno".equals(name)?"yyyy-MM-dd":"chiusura".equals(name)?"dd-MM-yyyy":"dd/MM/yyyy"));
  }

  private final ObjectNode index=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist.v3/index.json")));
  private final CodelistV3 engine=new CodelistV3();
  private final Set<String> options=new TreeSet<>();
  private ObjectNode model,pin,artifacts;
  private ArrayNode leaves;

  CsvAgreementV3Test() throws Exception {}

  static ObjectNode vocabulary(String name) throws Exception {
    return parse(Files.readAllBytes(Path.of("contracts/ouf.codelist.v3/vectors/"+name+".json")))
        .withObject("/published/rule");
  }

  private ObjectNode leaf(String field,String node,String property,String reader) {
    var leaf=leaves.addObject().put("field",field).put("verdict","FIT").put("action","INCLUDE").put("reader",reader)
        .put("reason","Colonna "+field+".").put("policyRef",RowV2.CSV_POLICY);
    boolean open=options.contains("open");
    leaf.put("dataAccessLabel",open?"OPEN":"RESTRICTED").put("accessReason",open?RowV2.OPEN_REASON:RowV2.RESTRICTED_REASON);
    leaf.putArray("alternatives");
    leaf.putArray("dependsOn");
    leaf.putArray("evidenceRefs").add("file");
    leaf.putObject("target").put("node",node).put("direction","FORWARD").put("role","PROPERTY").put("propertyIri",property);
    return leaf;
  }

  // Semantic derives the names of a rule from its content, so two columns never share a rule.
  private static ObjectNode published(ObjectNode proposal,Set<String> used,JsonNode manifest,ObjectNode shape) {
    var rule=shape.deepCopy().put("ruleVersion",1);
    rule.remove(List.of("ruleId","valueMapRef"));
    for (String key:List.of("field","validity")) rule.set(key,proposal.get(key));
    var target=proposal.get("target").<ObjectNode>deepCopy();
    target.set("schemeIri",manifest.get("schemeIri"));
    rule.set("target",target);
    var routes=rule.putArray("routes");
    var names=new LinkedHashSet<String>();
    for (var field:proposal.get("fields")) if (used.contains(field.get("field").asText())) {
      var route=(ObjectNode)shape.at("/routes/0").deepCopy();
      for (String key:List.of("field","placeholders")) route.set(key,field.get(key));
      if (route.has("labelPolicy")) route.set("labelPolicy",proposal.get("labelPolicy"));
      routes.add(route);
      names.add(field.get("field").asText());
    }
    names.remove(proposal.get("field").asText());
    var ignore=rule.withObject("/combination").putArray("ignoreEmpty");
    for (var name:proposal.get("ignoreEmpty")) if (names.contains(name.asText())) ignore.add(name);
    if (proposal.get("validity").has("field")) names.add(proposal.at("/validity/field").asText());
    rule.set("dependsOn",JSON.valueToTree(names));
    String id=hash(rule).substring(7);
    return rule.put("ruleId","urn:ouf:codelist:rule:"+id).put("valueMapRef","urn:ouf:codelist:map:"+id+"@"+RELEASE);
  }

  private ObjectNode proposal(String field,String node,JsonNode shape) {
    var leaf=leaf(field,node,shape.at("/target/propertyIri").asText(),"VALUE_MAP_V2");
    ((ObjectNode)leaf.get("target")).put("role","CONCEPT");
    var p=leaf.putObject("codelist").put("contract",CodelistCsvV2.PROPOSAL3).put("field",field);
    var target=shape.get("target").<ObjectNode>deepCopy();
    p.set("target",target.put("node",node));
    p.set("validity",shape.get("validity").<ObjectNode>deepCopy());
    p.set("labelPolicy",shape.at("/routes/0/labelPolicy"));
    if (p.get("labelPolicy").isMissingNode()) {
      var policy=p.putObject("labelPolicy");
      policy.putArray("languages").add("it");
      policy.putArray("kinds").add("PREF").add("ALT");
    }
    p.putArray("fields").addObject().put("field",field).putArray("placeholders");
    p.putArray("ignoreEmpty");
    return p;
  }

  private RowSemantic semantic(ObjectNode shape) {
    var semantic=mock(RowSemantic.class);
    when(semantic.thirdEnabled()).thenReturn(true);
    when(semantic.checkpoint(any(),any(),eq(false),any())).thenReturn(mock(CodelistCheckpoint.class));
    when(semantic.codelistCsv(anyString(),any(),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      var p=request.withObject("/proposal");
      var used=options.contains("joint")?RowModel.index(p.get("fields"),"field").keySet():Set.of(p.get("field").asText());
      var rule=published(p,used,index.get("manifest"),shape);
      var evidence=request.get("evidence");
      var receipt=JSON.createObjectNode().put("contract","ouf.codelist.receipt.v3");
      receipt.setAll((ObjectNode)evidence.get("context"));
      for (String key:List.of("field","indexHash")) receipt.set(key,rule.get(key));
      receipt.put("assessmentRef",UUID.nameUUIDFromBytes(hash(p).getBytes(StandardCharsets.UTF_8)).toString())
          .put("ruleHash",hash(rule)).put("evidenceHash",hash(evidence));
      // The live matcher ignores proposed columns that its rule does not use.
      var names=new HashSet<>(RowModel.strings(rule.get("dependsOn")));
      names.add(rule.get("field").asText());
      var resolver=engine.new Resolver(rule,CodelistIndexV2.reconstruct(index.get("manifest"),index.get("pages"),rule,RowSchema.CodesV3.V3));
      for (String bucket:List.of("distinct","rows")) {
        var counts=receipt.putObject(bucket);
        for (String key:List.of("total","positive","negative","doubt","missing")) counts.put(key,0);
        for (var item:evidence.get("observations")) {
          var input=JSON.createArrayNode();
          for (var cell:item.get("input")) if (names.contains(cell.get("field").asText())) input.add(cell);
          var value=resolver.resolve(input);
          String kind="FIELD_MISSING".equals(value.get("reason").asText())?"missing":value.get("class").asText().toLowerCase(Locale.ROOT);
          int n="rows".equals(bucket)?item.get("frequency").asInt():1;
          for (String key:List.of("total",kind)) counts.put(key,counts.get(key).asInt()+n);
        }
      }
      var rows=receipt.get("rows");
      receipt.put("status",rows.get("negative").asInt()+rows.get("doubt").asInt()>0?"VERIFIED_PARTIAL":"VERIFIED");
      var published=JSON.createObjectNode().put("contract",CodelistCsvV2.PUBLISHED3).put("ruleHash",hash(rule));
      published.set("rule",rule);
      published.putObject("verification").put("receiptHash",hash(receipt)).set("assessmentRef",receipt.get("assessmentRef"));
      artifacts.set(hash(receipt),receipt);
      artifacts.set(hash(evidence),evidence);
      var reply=JSON.createObjectNode();
      reply.set("extensions",request.get("extensions"));
      reply.set("summary",CodelistCsvV2.summary(receipt));
      reply.set("receipt",receipt);
      reply.set("published",published);
      return reply;
    });
    when(semantic.terms(anyString(),any())).thenAnswer(call->{
      var reply=call.getArgument(1,ObjectNode.class).deepCopy();
      var term=JSON.createObjectNode().put("artifactType","VOCABULARY").put("semanticVersion","1");
      term.set("semanticId",reply.at("/terms/0"));
      for (String key:List.of("publicationSetId","revisionId")) term.set(key,index.at("/manifest/"+key));
      reply.putArray("terms").add(term);
      return reply;
    });
    return semantic;
  }

  private static String id(int n) { return "20000000-0000-4000-8000-%012d".formatted(n); }

  private ObjectNode build(String choices) throws Exception {
    options.addAll(List.of(choices.split(" ")));
    boolean local=options.contains("local");
    var review=(ObjectNode)RowCsvLocalKeyTest.vector("V1").at("/revision1/reviewInput");
    model=(ObjectNode)review.get("model");
    pin=(ObjectNode)review.get("pin");
    artifacts=JSON.createObjectNode();
    ObjectNode manifest=(ObjectNode)RowCsvLocalKeyTest.vector("V1").at("/revision1/evidence/manifest");
    manifest.put("publicationSetId",RELEASE).putArray("valueMaps");
    var catalog=((ObjectNode)model.get("catalog")).put("publicationSetId",RELEASE).put("hash",hash(manifest));
    pin.set("catalog",catalog);
    pin.set("generation",index.at("/manifest/generation"));
    pin.put("observedDate",DAY).putArray("extensions").add(CodelistProfiles.V3);

    var plan=(ObjectNode)model.get("plan");
    leaves=plan.putArray("leaves");
    var key=leaf("id_sede","record","urn:fixture:prisma:sigla","IDENTITY");
    ((ObjectNode)key.get("target")).put("role","IDENTITY");
    if (local) {
      key.put("dataAccessLabel","RESTRICTED").put("accessReason",RowV2.RESTRICTED_REASON);
      ((ObjectNode)key.get("target")).put("role","LOCAL_KEY").remove("propertyIri");
    }
    if (options.contains("reserved"))
      key.put("dataAccessLabel","RESTRICTED").put("accessReason",RowV2.RESTRICTED_REASON);
    if (options.contains("linked")) {
      var node=((ArrayNode)plan.get("nodes")).addObject().put("id","luogo").put("parent","record").put("portion","")
          .put("reason","Oggetto collegato.");
      node.putArray("evidenceRefs").add("file");
      var step=node.putArray("path").addObject().put("propertyIri","urn:fixture:luogo").put("classIri","urn:fixture:prisma:Luogo")
          .put("optionalKey",options.contains("keyed")).put("direction","FORWARD");
      step.putArray("key");
      if (options.contains("keyed")) ((ArrayNode)step.get("key")).add("sede");
      if (!options.contains("alone")) leaf("sede","luogo","urn:fixture:prisma:nome","IDENTITY");
    }
    var shape=vocabulary("04-label");
    ((ObjectNode)shape.get("target")).put("rangeIri","urn:fixture:class");
    shape.putObject("validity").put("clock","OBSERVATION_DATE").put("sourceCurrent",true).put("observedDate",DAY)
        .put("requireInterval",true).put("from","1999-01-01").put("until","2040-01-01");
    if (options.contains("nested")) {
      var node=((ArrayNode)plan.get("nodes")).addObject().put("id","comune").put("parent","luogo").put("portion","")
          .put("reason","Oggetto collegato al luogo.");
      node.putArray("evidenceRefs").add("file");
      var path=node.putArray("path");
      for (String name:List.of("zona","comune")) path.addObject().put("propertyIri","urn:fixture:"+name)
          .put("classIri","urn:fixture:prisma:"+("zona".equals(name)?"Zona":"Comune")).put("optionalKey",true)
          .put("direction","FORWARD").putArray("key").add("voce");
    }
    var p=proposal("voce",options.contains("nested")?"comune":options.contains("remote")?"luogo":"record",shape);
    leaf("titolo","record","urn:fixture:prisma:titolo","IDENTITY");
    if (options.contains("same")) leaf("nota","luogo","urn:fixture:prisma:titolo","IDENTITY");
    if (options.contains("both")) proposal("categoria","luogo",shape);
    if (options.contains("joint")) {
      p.withArray("fields").addObject().put("field","titolo").putArray("placeholders").add("Otto");
      if (options.contains("lenient")) p.withArray("ignoreEmpty").add("titolo");
    }
    if (options.contains("two")) {
      var second=shape.deepCopy();
      second.withObject("/target").put("propertyIri","urn:fixture:prisma:categoria");
      proposal("categoria","record",second);
    }
    if (options.contains("typed")) {
      leaf("posti","record","urn:fixture:prisma:posti","INTEGER_V1");
      leaf("importo","record","urn:fixture:prisma:importo","DECIMAL_COMMA_V1");
      leaf("giorno","record","urn:fixture:prisma:giorno","DATE_ISO_V1");
      leaf("avvio","record","urn:fixture:prisma:avvio","DATE_DMY_V1");
    }
    if (options.contains("proved")) {
      leaf("posti","record","urn:fixture:prisma:posti","INTEGER_V1");
      leaf("giorno","record","urn:fixture:prisma:giorno","DATE_ISO_V1");
    }
    if (options.contains("italian")) {
      leaf("giorno","record","urn:fixture:prisma:giorno","DATE_ISO_V1");
      leaf("scadenza","record","urn:fixture:prisma:scadenza","DATE_DMY_V1");
      leaf("chiusura","record","urn:fixture:prisma:chiusura","DATE_DMY_DASH_V1");
    }
    if (options.contains("partial")) {
      leaf("posti","record","urn:fixture:prisma:posti","INTEGER_V1");
      leaf("giorno","record","urn:fixture:prisma:giorno","DATE_ISO_V1");
      leaf("scadenza","record","urn:fixture:prisma:scadenza","DATE_DMY_V1");
      leaf("chiusura","record","urn:fixture:prisma:chiusura","DATE_DMY_DASH_V1");
      // The only property of the linked object.
      leaf("avvio","luogo","urn:fixture:prisma:avvio","DATE_DMY_V1");
    }
    if (options.contains("dated")) {
      if (!options.contains("typed")) leaf("giorno","record","urn:fixture:prisma:giorno","DATE_ISO_V1");
      p.withArray("fields").addObject().put("field","titolo").putArray("placeholders");
      p.withArray("ignoreEmpty").add("titolo");
      p.set("validity",JSON.createObjectNode().put("clock","FIELD_DATE").put("field","giorno").put("requireInterval",true)
          .put("from","1999-01-01").put("until","2040-01-01"));
    }
    if (options.contains("excluded")) {
      var out=leaves.addObject().put("field","nota").put("verdict","ABSTAIN").put("action","EXCLUDE")
          .put("reason","Esclusione esplicita.").put("policyRef",RowV2.CSV_POLICY).put("dataAccessLabel","RESTRICTED")
          .put("accessReason",RowV2.RESTRICTED_REASON);
      for (String name:List.of("alternatives","dependsOn")) out.putArray(name);
      out.putArray("evidenceRefs").add("file");
    }

    var header=new ArrayList<String>();
    for (var leaf:leaves) header.add(leaf.get("field").asText());
    var csv=new StringBuilder(String.join(";",header)).append('\n');
    boolean partial=options.contains("partial");
    for (int n=0;n<(partial?many:KEYS.length);n++) {
      var line=new ArrayList<String>();
      // Two records never own the same linked object: its key names one record only.
      for (String name:header) line.add(options.contains("nested") && "voce".equals(name) && n==9?"L'isola"
          :options.contains("keyed") && "sede".equals(name) && !CELLS.get(name)[n].isBlank()?CELLS.get(name)[n]+" "+n
          :partial?partial(name,n):"id_sede".equals(name)?KEYS[n]
          :n==1 && options.contains("dirty") && Set.of("posti","importo","giorno","avvio").contains(name)?"n.d.":(ITALIAN.containsKey(name)?ITALIAN:CELLS).get(name)[n]);
      csv.append(String.join(";",line)).append('\n');
    }
    var raw=csv.toString().getBytes(StandardCharsets.UTF_8);
    var proofs=RowCsv.prove(pin.get("sourceId").asText(),pin.get("unitProfileRef"),
        model.at("/source/schemaVersion").asText(),";",raw,
        partial?RowCsvReaderProofs.V3:options.contains("italian")?RowCsvReaderProofs.V2:RowCsvReaderProofs.V1,partial?RULE:null);
    var source=proofs.source();
    model.set("source",source);
    pin.put("profileHash",hash(source)).set("fileHash",source.at("/observed/fileHash"));
    ((ObjectNode)model.at("/evidence/0")).set("detail",pin.get("fileHash"));

    boolean proved=options.contains("proved") || options.contains("italian") || partial;
    if (proved) prove(proofs,header);

    model.remove("result");
    CodelistPractice.verifyCsv(model,pin,RowCsvFiles.columns(model,raw),semantic(shape),()->{},null);
    RowDraft.first(UUID.fromString(model.get("analysisId").asText()),pin,source,restricted(model),null,true);
    RowSchema.csvPlan(model,local);
    var result=model.putObject("result").put("status","PASS");
    result.set("binding",RowModel.binding(model));
    var rules=result.putArray("rules");
    for (String code:List.of("GROUP_PARTITION","RECORD_CLASS","TARGET_OWNER","TERMINAL_RANGE")) {
      var rule=rules.addObject().put("code",code).put("owner","SEMANTIC").put("severity","INFO").put("status","PASS");
      boolean fields=code.startsWith("T");
      rule.put("phase",fields?"FIELDS":"ROW").putArray("proof").add("file");
      rule.set("fields",fields?source.at("/projection/header"):JSON.createArrayNode());
    }
    RowModel.validate(model,manifest,true);

    var terms=new RowCsvTerms(model,pin,true);
    var reply=terms.request();
    var ids=reply.remove("terms");
    var found=reply.putArray("terms");
    for (var iri:ids) {
      String type=iri.asText().equals("urn:fixture:luogo")?"RELATIONSHIP":Character.isUpperCase(
          iri.asText().charAt(iri.asText().lastIndexOf(':')+1))?"CLASS":"PROPERTY";
      found.addObject().put("semanticId",iri.asText()).put("artifactType",type).put("semanticVersion","1")
          .put("publicationSetId",RELEASE).put("revisionId",id(100+found.size()));
    }
    var approval=new RowCsvCompiler.Approval(UUID.fromString(pin.get("practiceRef").asText()),UUID.fromString(id(1)),
        UUID.fromString(id(2)),hash(model),2,model,manifest,terms.configuration(reply),pin.get("generation").asText(),
        "object://fixture/approved",NOW,"test","policy:fixture",
        proved?hash(proofs.transport()):null,partial?RULE:null,options.contains("open") && options.contains("linked"),RowCsvChoices.NONE,null);
    var check=RowCsvCompiler.compile(new PublishedBundleCompiler(new CanonicalHash(JSON)),approval,raw,true);

    var out=JSON.createObjectNode().put("csv",csv.toString());
    out.set("candidate",check);
    out.set("grant",grant(check));
    out.set("artifacts",artifacts);
    return out;
  }

  // The live path admits a number or a date only with the proof of every cell.
  private void prove(RowCsvReaderProofs proofs,List<String> header) {
    var evidence=(ArrayNode)model.get("evidence");
    evidence.addObject().put("id",RowCsvReaderBinding.MARKER).put("kind","DECLARED").put("ref",proofs.full().get("contract").asText())
        .put("detail",hash(proofs.transport()));
    for (var leaf:leaves) if (RowCsvReaderProofs.Reader.named(leaf.path("reader").asText())!=null) {
      int n=header.indexOf(leaf.get("field").asText());
      var refs=((ObjectNode)leaf).withArray("evidenceRefs").add(RowCsvReaderBinding.MARKER).add("assessment-"+n).add("reader-"+n);
      evidence.addObject().put("id","assessment-"+n).put("kind","DECLARED").put("ref","urn:fixture:assessment:"+n)
          .put("detail",hash(refs));
      evidence.addObject().put("id","reader-"+n).put("kind","DECLARED")
          .put("ref","http://www.w3.org/2001/XMLSchema#"+("INTEGER_V1".equals(leaf.get("reader").asText())?"integer":"date"))
          .set("detail",proofs.transport().at("/columns/"+n+"/columnHash"));
    }
    RowDraft.readers(model,proofs);
  }

  // Opening is a THS choice. The proposal itself must be restricted.
  private static ObjectNode restricted(ObjectNode model) {
    var copy=model.deepCopy();
    for (var leaf:copy.at("/plan/leaves"))
      ((ObjectNode)leaf).put("dataAccessLabel","RESTRICTED").put("accessReason",RowV2.RESTRICTED_REASON);
    return copy;
  }

  private ObjectNode grant(ObjectNode check) {
    var mapping=check.get("mapping");
    var until=READ.plusSeconds(600);
    var facts=RowCsvGrant.preflight(check,new RowPeriodicGrant.Profile("worker",hash(pin),RowCsvGrant.CONTENT,until),READ);
    var archive=check.deepCopy();
    var proofs=archive.withObject("/evidence").putArray("attestations");
    for (String name:List.of("INGESTION_RUNTIME","UDP")) {
      var proof=proofs.addObject().put("consumer",name).put("compatible",true).put("expiresAt",until.toString())
          .put("attestationRef","UDP".equals(name)?id(3):"ingestion:"+hash(check).substring(7));
      CodelistProfiles.attach(proof,mapping);
      for (String k:List.of("configurationHash","configRevision","bundleHash")) proof.set(k,mapping.get(k));
    }
    RowLotCommands.install(UUID.fromString(id(4)),archive,check.get("asset"));
    var request=JSON.createObjectNode().put("publicationId",id(5));
    var lot=request.putObject("lot").put("partitionKey","part-0").put("sequenceNo",1).putNull("baseVisibleHash")
        .put("lotId",id(6)).put("ingestionRunId",id(7));
    lot.set("revision",model.get("revision"));
    for (String k:List.of("scope","bundleHash")) lot.set(k,facts.get(k));
    request.put("commandHash",hash(RowPeriodicGrant.command(lot)));
    var base=RowCsvGrant.headQuery(lot).put("sequenceNo",0);
    for (String k:List.of("lotId","ingestionRunId","visibleHash","outcomeHash")) base.putNull(k);
    request.set("base",base);
    var events=JSON.createObjectNode();
    for (String owner:List.of("ONBOARDING","AUTHORIZATION")) {
      var event=events.putArray(owner).addObject().put("revoked",false).put("sequence",1)
          .put("effectiveAt",NOW.toString()).put("version",pin.get("practiceRef").asText());
      event.set("eventId",request.get("publicationId"));
      event.set("scope",facts.get("scope"));
      for (String k:List.of("tenant","sourceId")) event.set(k,facts.get("scope").get(k));
    }
    var pair=RowCsvGrant.pair(facts,request,check,proofs,events,until,READ);
    RowCsvGrant.verifyOriginal(pair,facts,request,check,events);
    return pair;
  }

  @ParameterizedTest(name="{0}") @CsvSource({
      "vocabulary,plain",
      "local-key,local",
      "excluded,local excluded",
      "typed,typed",
      "local-typed,local typed excluded",
      "dated,dated",
      "local-dated,local dated",
      "linked,linked",
      "local-linked,local linked typed",
      "joint,joint",
      "local-joint,local joint lenient linked",
      "two-vocabularies,local two excluded",
      "alone,linked remote alone",
      "local-alone,local linked remote alone joint lenient",
      "alone-joint,linked remote alone joint",
      "nested,linked nested",
      "local-nested,local linked nested typed",
      "open-local-nested,open local linked nested",
      "typed-dirty,local typed dirty",
      "local-proved,local linked proved",
      "dated-dmy,italian",
      "dated-partial,linked alone partial",
      "open-linked,open linked",
      "open-linked-reserved,open linked reserved",
      "remote,local linked remote",
      "keyed,linked keyed",
      "shared-text,local linked same",
      "shared-vocabulary,linked both",
      "local-shared-vocabulary,local linked both",
      "open-shared-vocabulary,open linked both"})
  void candidatesStayAligned(String name,String choices) throws Exception {
    var actual=canonical(build(choices))+"\n";
    var file=ROOT.resolve(name+".json");
    if (Boolean.getBoolean("csv.agreement.write")) {
      Files.createDirectories(ROOT);
      Files.writeString(file,actual);
      Files.writeString(ROOT.resolve("index.json"),canonical(index)+"\n");
    }
    assertEquals(hash(parse(Files.readAllBytes(file))),hash(parse(actual.getBytes(StandardCharsets.UTF_8))));
  }

  @ParameterizedTest @ValueSource(ints={10_000,100_000})
  void aLargeFileWithAVocabularyFollowsTheSamePath(int rows) throws Exception {
    many=rows;
    var threads=(com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
    long bytes=threads.getCurrentThreadAllocatedBytes(),start=System.nanoTime();
    var candidate=build("linked partial").get("candidate");
    System.out.println("MISURA vocabolario righe="+rows+" ms="+(System.nanoTime()-start)/1_000_000
        +" MB allocati="+(threads.getCurrentThreadAllocatedBytes()-bytes>>20));
    assertEquals(rows,candidate.at("/asset/rowHashes").size());
    assertEquals(rows,candidate.at("/asset/rowGroups").size());
  }

  @org.junit.jupiter.api.Test void aThresholdChangedAfterTheOpeningDoesNotReachTheCompilation() throws Exception {
    // build() compiles with the rule of the practice. Any other rule gives another proof.
    var raw=build("linked alone partial").get("csv").asText().getBytes(StandardCharsets.UTF_8);
    RowCsv.freeze(model,raw,RowCsvChoices.NONE,null,true,RULE);
    for (var other:List.of(new RowCsvReaderProofs.PartialRule(980,100),new RowCsvReaderProofs.PartialRule(990,101)))
      assertEquals(RowCsvReaderProofs.MISMATCH,assertThrows(IllegalArgumentException.class,
          ()->RowCsv.freeze(model,raw,RowCsvChoices.NONE,null,true,other)).getMessage());
    assertEquals(RowCsvReaderProofs.INVALID,assertThrows(IllegalArgumentException.class,
        ()->RowCsv.freeze(model,raw,RowCsvChoices.NONE,null,true,null)).getMessage());
  }

  @ParameterizedTest @ValueSource(strings={"/target/schemeIri","/target/level","/indexHash","/unmatchedPolicy"})
  void onePropertyKeepsOneVocabulary(String path) throws Exception {
    var include=(ArrayNode)build("linked both").at("/candidate/mapping/include");
    var shared=new ArrayList<JsonNode>();
    for (var leaf:include) if ("urn:fixture:property".equals(leaf.at("/target/propertyIri").asText())) shared.add(leaf);
    assertEquals(2,shared.size());
    assertTrue(RowCsvCompiler.sameVocabulary(shared.get(0),shared.get(1)));
    var rule=(ObjectNode)shared.get(1).at("/codelist/rule");
    int cut=path.lastIndexOf('/');
    ((ObjectNode)rule.at(path.substring(0,cut))).put(path.substring(cut+1),"urn:other");
    var index=new RowCsvCompiler.PropertyIndex();
    index.add(shared.get(0));
    assertEquals("CSV_PROPERTY_RULE_CONFLICT",
        assertThrows(IllegalArgumentException.class,()->index.add(shared.get(1))).getMessage());
  }
}
