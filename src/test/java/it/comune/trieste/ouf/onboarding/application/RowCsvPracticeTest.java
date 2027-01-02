package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

class RowCsvPracticeTest {
  @Test void typedEvidenceBindsOrdinalReaderRangeAndIdentity() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/ouf.csv-reader-proofs.v1/01.json")));
    var p=RowCsvReaderProofs.project((ObjectNode)v.get("source"),(ObjectNode)v.get("proofs"));
    var model=JSON.createObjectNode();
    model.set("source",p.source());
    var plan=model.putObject("plan");
    var key=plan.putArray("groups").addObject().putArray("key");
    var leaf=plan.putArray("leaves").addObject().put("action","INCLUDE").put("field","c0")
        .put("reader","INTEGER_V1").put("verdict","FIT");
    leaf.putObject("target").put("role","PROPERTY").put("direction","FORWARD").put("propertyIri","urn:test");
    leaf.putArray("evidenceRefs").add("file").add("csv-typed-v1").add("assessment-0").add("reader-0");
    var evidence=model.putArray("evidence");
    evidence.addObject().put("id","file").put("kind","OBSERVED").put("ref","table:0").set("detail",p.full().get("fileHash"));
    evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED").put("ref",RowCsvReaderProofs.V1)
        .put("detail",hash(p.transport()));
    evidence.addObject().put("id","assessment-0").put("kind","DECLARED").put("ref","urn:receipt").put("detail",hash(leaf));
    var range=evidence.addObject().put("id","reader-0").put("kind","DECLARED")
        .put("ref","http://www.w3.org/2001/XMLSchema#int");
    range.set("detail",p.transport().at("/columns/0/columnHash"));
    RowDraft.readers(model,p);
    var sent=model.deepCopy();
    RowCsvReaderBinding.references(sent);
    assertThatThrownBy(()->RowCsvReaderBinding.restore(sent,p.source(),p)).hasMessage(RowCsvReaderProofs.MISMATCH);
    sent.set("source",CodelistChatProjection.source(p.source()));
    var unsolicited=sent.deepCopy();
    ((ObjectNode)unsolicited.at("/evidence/3")).put("detail",hash(leaf));
    assertThatThrownBy(()->RowCsvReaderBinding.restore(unsolicited,p.source(),p)).hasMessage(RowCsvReaderProofs.MISMATCH);
    RowCsvReaderBinding.restore(sent,p.source(),p);
    assertThat(sent).isEqualTo(model);
    RowDraft.readers(sent,p);
    key.add("c0");
    assertThatThrownBy(()->RowDraft.readers(model,p)).hasMessage("CSV_IDENTITY_READER_FORBIDDEN");
    key.removeAll();
    leaf.put("reader","DATE_ISO_V1");
    assertThatThrownBy(()->RowDraft.readers(model,p)).hasMessage("CSV_READER_BINDING_MISMATCH");
    leaf.put("reader","INTEGER_V1");
    range.put("ref","http://www.w3.org/2001/XMLSchema#date");
    assertThatThrownBy(()->RowDraft.readers(model,p)).hasMessage("CSV_READER_BINDING_MISMATCH");
    range.put("detail",hash(model));
    assertThatThrownBy(()->RowDraft.readers(model,p)).hasMessage("CSV_READER_PROOF_MISMATCH");
  }

  private static ObjectNode typed(RowCsvReaderProofs p,String contract,int column,String reader) {
    var model=JSON.createObjectNode();
    model.set("source",p.source());
    var leaf=model.putObject("plan").putArray("leaves").addObject().put("action","INCLUDE").put("field","c"+column)
        .put("reader",reader).put("verdict","FIT");
    leaf.putObject("target").put("role","PROPERTY").put("direction","FORWARD").put("propertyIri","urn:test");
    leaf.putArray("evidenceRefs").add("file").add("csv-typed-v1").add("assessment-"+column).add("reader-"+column);
    var evidence=model.putArray("evidence");
    evidence.addObject().put("id","file").put("kind","OBSERVED").put("ref","table:0").set("detail",p.full().get("fileHash"));
    evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED").put("ref",contract).put("detail",hash(p.transport()));
    evidence.addObject().put("id","assessment-"+column).put("kind","DECLARED").put("ref","urn:receipt").put("detail",hash(leaf));
    evidence.addObject().put("id","reader-"+column).put("kind","DECLARED").put("ref","http://www.w3.org/2001/XMLSchema#date")
        .set("detail",p.transport().at("/columns/"+column+"/columnHash"));
    return model;
  }

  @Test void italianDatesNeedTheProofOfTheirOwnContract() throws Exception {
    String first="ouf.csv-reader-proofs.v1", second="ouf.csv-reader-proofs.v2";
    var v=parse(Files.readAllBytes(Path.of("contracts",second,"01.json")));
    var p=RowCsvReaderProofs.project((ObjectNode)v.get("source"),(ObjectNode)v.get("proofs"));
    assertThat(p.marker().path("contract").asText()).isEqualTo(second);
    assertThat(p.envelope().path("contract").asText()).isEqualTo(second);
    // A doubtful order (column 5) reaches the person as a proposal. It is not a refusal.
    for (var good:Map.of(1,"DATE_ISO_V1",4,"DATE_DMY_V1",5,"DATE_DMY_V1",6,"DATE_DMY_DASH_V1").entrySet()) {
      var model=typed(p,second,good.getKey(),good.getValue());
      assertThat(RowCsvReaderBinding.present(model)).isTrue();
      RowDraft.readers(model,p);
      for (String reader:List.of("INTEGER_V1","DATE_ISO_V1","DATE_DMY_V1","DATE_DMY_DASH_V1"))
        if (!reader.equals(good.getValue())) assertThatThrownBy(()->RowDraft.readers(typed(p,second,good.getKey(),reader),p))
            .as(good.getKey()+" "+reader).hasMessage("CSV_READER_BINDING_MISMATCH");
      assertThatThrownBy(()->RowDraft.readers(typed(p,first,good.getKey(),good.getValue()),p)).hasMessage("CSV_READER_PROOF_MISMATCH");
    }
    // A column with one unreadable value is never proven.
    assertThatThrownBy(()->RowDraft.readers(typed(p,second,7,"DATE_DMY_V1"),p)).hasMessage("CSV_READER_BINDING_MISMATCH");

    var old=RowCsv.prove(p.source().get("sourceId").asText(),p.source().get("unitProfileRef"),"1",";",
        v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8),first);
    RowDraft.readers(typed(old,first,1,"DATE_ISO_V1"),old);
    var italian=typed(old,first,4,"DATE_DMY_V1");
    assertThatThrownBy(()->RowDraft.readers(italian,old)).hasMessage("CSV_READER_BINDING_MISMATCH");
    // Not even as a reader without evidence.
    italian.withObject("/plan/leaves/0").putArray("evidenceRefs").add("file");
    italian.withArray("evidence").remove(3);
    assertThatThrownBy(()->RowDraft.readers(italian,old)).hasMessage("CSV_READER_BINDING_MISMATCH");
  }

  @Test void aFewUnreadableCellsLeaveTheReaderOfTheThirdContract() throws Exception {
    String second="ouf.csv-reader-proofs.v2", third="ouf.csv-reader-proofs.v3";
    var v=parse(Files.readAllBytes(Path.of("contracts",third,"01.json")));
    var p=RowCsvReaderProofs.project((ObjectNode)v.get("source"),(ObjectNode)v.get("proofs"));
    assertThat(p.marker().path("contract").asText()).isEqualTo(third);
    for (var good:Map.of(1,"DATE_ISO_V1",2,"DATE_DMY_V1",3,"DATE_DMY_DASH_V1",4,"DATE_DMY_V1").entrySet()) {
      RowDraft.readers(typed(p,third,good.getKey(),good.getValue()),p);
      for (String reader:List.of("INTEGER_V1","DATE_ISO_V1","DATE_DMY_V1","DATE_DMY_DASH_V1"))
        if (!reader.equals(good.getValue())) assertThatThrownBy(()->RowDraft.readers(typed(p,third,good.getKey(),reader),p))
            .as(good.getKey()+" "+reader).hasMessage("CSV_READER_BINDING_MISMATCH");
    }
    // A second format, then an order that nobody can settle.
    for (int column:List.of(5,8)) assertThatThrownBy(()->RowDraft.readers(typed(p,third,column,"DATE_DMY_V1"),p))
        .hasMessage("CSV_READER_BINDING_MISMATCH");
    // The same cells in a practice of the second contract stay text.
    var old=RowCsv.prove(p.source().get("sourceId").asText(),p.source().get("unitProfileRef"),"1",";",
        v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8),second);
    assertThatThrownBy(()->RowDraft.readers(typed(old,second,2,"DATE_DMY_V1"),old)).hasMessage("CSV_READER_BINDING_MISMATCH");
  }

  @Test void onlyThePublicationSetMayChangeForEachSelectedBinding() throws Exception {
    var vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var pin=vector.get("pin");
    var terms=new RowCsvTerms(vector.at("/rounds/0/callback/model"),pin);
    var reply=vector.get("terms").<ObjectNode>deepCopy();
    var frozen=terms.configuration(reply).deepCopy();
    var newRelease=pin.get("catalog").<ObjectNode>deepCopy().put("publicationSetId",UUID.randomUUID().toString());
    var generation=JSON.getNodeFactory().textNode("new-generation");
    reply.set("catalog",newRelease);
    reply.set("generation",generation);
    reply.path("terms").forEach(term->((ObjectNode)term).put("publicationSetId",newRelease.path("publicationSetId").asText()));
    assertThat(terms.sameBindings(frozen,reply,newRelease,generation)).isTrue();
    assertThat(terms.sameBindings(frozen,JSON.createObjectNode().put("code",RowSemantic.TERM_NOT_IN_RELEASE),
        newRelease,generation)).isFalse();
    for (var change:Map.of("revisionId",UUID.randomUUID().toString(),"semanticVersion","different",
        "artifactType","VALUE_MAP").entrySet()) {
      var changed=reply.deepCopy();
      ((ObjectNode)changed.at("/terms/0")).put(change.getKey(),change.getValue());
      assertThat(terms.sameBindings(frozen,changed,newRelease,generation)).isFalse();
    }
    assertThatThrownBy(()->terms.sameBindings(frozen,reply,newRelease,pin.get("generation")))
        .hasMessage("ROW_TERMS_RELEASE");
  }

  @Test void sameTenantAndPreviewDoNotMakeAnotherPersonTheOwner() throws Exception {
    var db=mock(JdbcClient.class);
    var grants=mock(AuthorizationPolicyRegistry.class);
    var practice=new RowCsvPractice(db,null,null,null,null,null,grants,null,null);
    ReflectionTestUtils.setField(practice,"mcp","mcp");
    var profile=UUID.randomUUID();
    var actor=new PrincipalContext("worker","tenant",PrincipalContext.ActorType.SERVICE,
        "mcp","acr","issuer","audience",Set.of(RowCsvPractice.PIN));
    var preview=Set.of("ouf.managed-source.preview");
    var owner=new PrincipalContext("owner","tenant",PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",preview);
    var other=new PrincipalContext("other","tenant",PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",preview);
    var row=mock(java.sql.ResultSet.class);
    when(row.getObject(1,UUID.class)).thenReturn(UUID.randomUUID());
    when(row.getString(2)).thenReturn("source");
    when(row.getString(3)).thenReturn(owner.issuer());
    when(row.getString(4)).thenReturn(owner.subjectId());
    var lookup=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(contains("p.profile_id=:id"))).thenReturn(lookup);
    when(lookup.query(org.mockito.ArgumentMatchers.<RowMapper<Object>>any())).thenAnswer(call->{
      var result=mock(JdbcClient.MappedQuerySpec.class);
      var target=call.<RowMapper<Object>>getArgument(0).mapRow(row,0);
      when(result.optional()).thenReturn(Optional.of(target));
      return result;
    });
    assertThatThrownBy(()->practice.pin(actor,()->other,profile,1)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->practice.source(actor,()->other,profile,1)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(grants);
    // Same profile, same grant. Only the owner reaches the service authorization check.
    var reached=new IllegalStateException("service authorization");
    doThrow(reached).when(grants).requireCsv(actor,"source",RowCsvPractice.PIN);
    assertThatThrownBy(()->practice.pin(actor,()->owner,profile,1)).isSameAs(reached);
    assertThatThrownBy(()->practice.source(actor,()->owner,profile,1)).isSameAs(reached);
    verify(lookup,times(4)).param("id",profile);
    verify(lookup,times(4)).param("t","tenant");
  }

  @Test void structuralDiagnosticsAreIndependentOfTheRowModel() {
    var profiler=new ManagedFileProfiler();
    for(String csv:List.of("id;val\n1;ok;\n","id;val\n1\n","id;val\n\n")) {
      var bytes=csv.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      assertThat(profiler.profile(bytes,"text/csv")).isEqualTo(v2(bytes));
    }
  }

  @Test void v2UsesTheSameClassifierForBothSeparatorCandidates() {
    var bytes="id;v;w,x\n1;ok;q; ;\n;;;;\n2;ok;q\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertThat(v2(bytes).metadata()).containsEntry("delimiter",";").containsEntry("rows",2);
  }

  private static ManagedFileProfiler.Profile v2(byte[] bytes) {
    return new ManagedFileProfiler().csvV2(bytes);
  }

  @Test void personalWarningsFollowHeaderNamesWhenPlanLeavesHaveADifferentOrder() {
    var bytes = "field_a;field_b;field_c\nAster Beta;neutral;2026-01-01\n"
        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var source = RowCsv.source("fixture",vector.at("/pin/unitProfileRef"),"projection-1",";",bytes);
    ObjectNode basis = vector.at("/rounds/0/proposal/basis").deepCopy();
    basis.set("source",source);
    var leaves = ((ObjectNode)basis.get("plan")).putArray("leaves");
    for (var field : List.of("field_c","field_a","field_b")) {
      ObjectNode leaf = vector.at("/rounds/0/proposal/basis/plan/leaves/0").deepCopy();
      leaves.add(leaf.put("field",field));
    }
    ((ObjectNode)basis.at("/plan/groups/0")).remove("key");
    var warnings = JSON.createObjectNode();
    RowCsv.freeze(basis,bytes,RowCsvChoices.NONE,warnings);
    assertThat(warnings).isEqualTo(JSON.createObjectNode().put("field_a","Possibile nome e cognome. Valori diversi con questa forma: 1 su 1.")
        .put("field_c","Verifica che le date non siano dati personali."));
  }

  @Test void rowsAcrossPhysicalLines() throws Exception {
    var cases=JSON.createArrayNode();
    for(var csv:List.of("id;val\r\n1;\"test\r\nok\"\r\n;;;;\r\n\"\"\r\n \t;\u00a0\r\n\r\n2;ok; ;\r\n",
        "id\n\n\"\"\n \nA\n","id;val\n1;\"multi\nline\"\n\n2\n","id;val\r1;ok\r2;ok;lost\r")) {
      var item=cases.addObject().put("csv",csv);
      var bytes=csv.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      var sep=csv.contains(";")?";":",";

      if(csv.endsWith("2\n") || csv.endsWith("lost\r")) {
        // The shared vector is the one of the readers that still refuse the file: here the row waits and the other enters.
        assertThat(RowCsv.source("fixture",vector.at("/pin/unitProfileRef"),"projection-1",sep,bytes).at("/observed/rowCount").intValue()).isEqualTo(2);
        assertThat(v2(bytes).metadata()).containsEntry("rows",2);
        item.put("errorLine",csv.endsWith("2\n")?5:3);
        continue;
      }
      var profile=v2(bytes);
      assertThat(profile.metadata()).containsEntry("delimiter",sep).containsEntry("rows",sep.equals(";")?2:3);
      // The shared vector retains the unfiltered record count, even for an invalid legacy width.
      try(var records=CsvFormatAdapter.format(sep,'"').parse(new java.io.StringReader(csv))) {
        item.put("legacyRows",records.getRecords().size());
      }
      var src=RowCsv.source("fixture",vector.at("/pin/unitProfileRef"),"projection-1",sep,bytes);
      assertThat(src.at("/observed/rowCount").intValue()).isEqualTo(sep.equals(";")?2:3);
      ObjectNode basis=vector.at("/rounds/0/proposal/basis").deepCopy();
      basis.set("source",src);
      var plan=(ObjectNode)basis.get("plan");
      var leaves=plan.putArray("leaves");
      for(var name:src.at("/projection/header")) {
        ObjectNode leaf=vector.at("/rounds/0/proposal/basis/plan/leaves/0").deepCopy();
        leaf.set("field",name);
        leaves.add(leaf);
      }
      ((ObjectNode)basis.at("/plan/groups/0")).remove("key");
      var frozen=RowCsvFiles.freeze(basis,bytes);
      item.set("observed",src.get("observed"));
      item.set("columns",frozen.columns());
      item.set("asset",frozen.asset());
    }
    var file=Path.of("contracts/row-qualification/righe.json");
    var data=JSON.createObjectNode().set("cases",cases);
    if(Boolean.getBoolean("writeCsvVector")) Files.writeString(file,canonical(data)+"\n");
    assertThat(canonical(parse(Files.readAllBytes(file)))).isEqualTo(canonical(data));
  }


  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={",",";"})
  void quotedHeaderAndOneDataRecord(String sep) {
    String other=sep.equals(";")?",":";";
    for (String header:List.of("id"+sep+"\"a"+other+"b"+other+"c\"",
        "\"a"+other+"\"\"b\r\nc\""+sep+"id","id"+other+"x"+other+"y"+sep+"label")) {
      var raw=(header+"\r\n1"+sep+"ok").getBytes(java.nio.charset.StandardCharsets.UTF_8);
      var profile=new CsvFormatAdapter().profile(raw);
      assertThat(profile.metadata()).containsEntry("delimiter",sep).containsEntry("rows",1);
      assertThat(profile.columns()).hasSize(2);
      if (!header.contains("\r")) {
        var src=RowCsv.source("fixture",vector.at("/pin/unitProfileRef"),"projection-1",sep,raw);
        assertThat(src.at("/projection/header/1").asText()).isEqualTo(profile.columns().get(1).name());
      }
    }
    var shortRow=("id"+sep+"label\n1"+sep+"ok\n2").getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertThat(new CsvFormatAdapter().profile(shortRow)).isEqualTo(v2(shortRow));
    assertThat(RowCsv.source("fixture",vector.at("/pin/unitProfileRef"),"projection-1",sep,shortRow)
        .at("/observed/columns/id/nullCount").intValue()).isEqualTo(1);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={",",";"})
  void consistentWrongDialectMustNotCountQuotedSeparators(String separator) {
    var other=separator.equals(";")?",":";";
    var field="a"+other+"b"+other+"c";
    var bytes=("id"+separator+"\""+field+"\"\n1"+separator+field).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var profile=new CsvFormatAdapter().profile(bytes);
    assertThat(profile.metadata()).containsEntry("delimiter",separator);
    assertThat(profile.columns().getLast().name()).isEqualTo(field);
  }

  @Test void completeReadBeatsAConsistentPrefix() {
    var adapter=new CsvFormatAdapter();
    for(String sep:List.of(";",",")) {
      var other=sep.equals(",")?";":",";
      for(int n=1;n<=12;n++) {
        String csv="a"+other+"b"+sep+"c\n"+("1"+other+"2"+sep+"x\n").repeat(n)
            +"\"3\""+sep+"y\n\"4\""+sep+"z\n";
        var bytes=csv.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(adapter.profile(bytes).metadata()).containsEntry("delimiter",sep).containsEntry("rows",n+2);
        assertThat(adapter.previewHeader(bytes)).containsExactly("a"+other+"b","c");
      }
    }
  }

  @Test void generatedTablesAgreeOnEmptiesShortRowsAndEscapedText() {
    var adapter=new CsvFormatAdapter();
    for(String sep:List.of(";",",")) for(String eol:List.of("\n","\r\n","\r")) {
      var other=sep.equals(",")?";":",";
      for(int n=1;n<=8;n++) {
        String cell="\"test"+other+sep+"\"\""+eol+"text\"";
        var bytes=("a"+sep+"b"+eol+("1"+sep+cell+eol+sep+eol+eol+"2"+eol).repeat(n))
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var profile=adapter.profile(bytes);
        assertThat(profile).isEqualTo(v2(bytes));
        assertThat(profile.metadata()).containsEntry("delimiter",sep).containsEntry("rows",2*n).containsEntry("usableRows",n);
        var source=RowCsv.source("fixture",vector.at("/pin/unitProfileRef"),"projection-1",sep,bytes);
        assertThat(source.at("/observed/rowCount").asInt()).isEqualTo(2*n);
        var one=("a"+eol+eol+(cell+eol).repeat(n)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(adapter.profile(one).metadata()).containsEntry("columns",1).containsEntry("rows",n);
      }
    }
  }

  @Test void bothProjectionsSkipEmptyRecords() {
    ObjectNode basis=vector.at("/rounds/1/proposal/basis").deepCopy();
    var csv=vector.path("csv").asText().stripTrailing()+"\n\n";
    var bytes=csv.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertThat(new CsvFormatAdapter().profile(bytes)).isEqualTo(v2(bytes));
    assertThat(v2(bytes).metadata()).containsEntry("rows",2);
    var src=basis.get("source");
    basis.set("source",RowCsv.source(src.path("sourceId").asText(),src.path("unitProfileRef"),
        src.path("schemaVersion").asText(),src.at("/projection/delimiter").asText(),bytes));
    assertThat(basis.at("/source/observed/rowCount").asInt()).isEqualTo(2);
    var asset=RowCsvFiles.freeze(basis,bytes).asset();
    assertThat(asset.size()).isEqualTo(4);
    assertThat(asset.get("rowGroups")).isEqualTo(JSON.createArrayNode().add("all").add("all"));
    assertThat(asset.path("rowHashes").size()).isEqualTo(2);
  }

  @Test void originalWithoutVocabularyProceedsButAnUnclassifiedMatchNeverLeavesTheOwner() {
    ObjectNode basis=vector.at("/rounds/1/proposal/basis").deepCopy();
    var columns=RowCsvFiles.columns(basis,vector.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var pin=vector.get("pin");
    var semantic=org.mockito.Mockito.mock(RowSemantic.class);
    RowCodelist.verifyDraft(basis,pin,null,columns,semantic);
    ((ObjectNode)basis.at("/plan/leaves/1")).putObject("codelist");
    assertThatThrownBy(()->RowCodelist.verifyDraft(basis,pin,null,columns,semantic))
        .hasMessageContaining("vocabolario");
    org.mockito.Mockito.verifyNoInteractions(semantic);
  }

  @Test void comparisonTrimsOnlyKeyComponents() {
    var basis=vector.at("/rounds/0/proposal/basis");
    ((ObjectNode)basis.at("/source/observed")).put("rowCount",3);
    var first=basis.at("/plan/leaves/0/field").asText();
    var second=basis.at("/plan/leaves/1/field").asText();
    ((ObjectNode)basis.at("/plan/leaves/1/target")).put("role","IDENTITY");
    var group=(ObjectNode)basis.at("/plan/groups/0");
    group.putArray("key").add(first).add(second);
    var columns=JSON.createObjectNode();
    var a=columns.putArray(first).add("A").add(" A ").add("B");
    var b=columns.putArray(second).add("1").add("2").add("2");
    var original=hash(columns);
    RowCsvFiles.keys(basis,columns,false);
    assertThat(hash(columns)).isEqualTo(original);
    b.set(1,"1\u00a0");
    assertThat(RowCsvFiles.outcome(RowCsvFiles.judged(basis,columns))).containsExactly("!KEY_REPEATED","!KEY_REPEATED","all");
    a.set(1,"\u0085\u202f");
    assertThat(RowCsvFiles.outcome(RowCsvFiles.judged(basis,columns))).containsExactly("all","!KEY_MISSING","all");
    a.set(1," A ");
    group.putArray("key").add(first);
    group.putArray("when").addObject().put("field",first).putArray("in").add(" A ");
    ((ObjectNode)basis.get("plan")).withArray("groups").addObject().put("id","rest").put("action","EXCLUDE")
        .put("reason","Other").putArray("when");
    RowCsvFiles.keys(basis,columns,false);
  }

  @Test void vectorChangesBindThePublishedConfiguration() {
    var first=vector.at("/rounds/0");
    var config=JSON.createObjectNode();
    config.set("pin",vector.get("pin"));
    config.set("model",first.at("/callback/model"));
    config.set("receiptRef",first.at("/receipt/receiptRef"));
    config.set("batchId",first.at("/proposal/batchId"));
    var selection=new RowCsvTerms(config.get("model"),config.get("pin"));
    config.set("configuration",selection.configuration((ObjectNode)vector.get("terms")));
    assertThat(hash(config)).isEqualTo(vector.at("/changes/configurationHash").asText());
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={",",";"})
  void profileSourceAndFrozenKeyShareUtf8Rules(String sep) throws Exception {
    ObjectNode basis=vector.at("/rounds/0/proposal/basis").deepCopy();
    ((ObjectNode)basis.at("/plan/groups/0")).putArray("key").add("Identità");
    ((ObjectNode)basis.at("/plan/leaves/0")).put("field","Identità");
    ((ObjectNode)basis.at("/plan/leaves/1")).put("field","url");
    JsonNode reference=null;
    for (String eol:List.of("\n","\r\n")) for (String bom:List.of("","\uFEFF")) {
      byte[] raw=(bom+"Identità"+sep+"url"+eol+"A"+sep+"\"Città è"+sep+"😀\nqui\""+eol+"B"+sep+eol)
          .getBytes(java.nio.charset.StandardCharsets.UTF_8);
      var profile=new CsvFormatAdapter().profile(raw);
      assertThat(profile.candidateKeys()).containsExactly("Identità");
      var source=RowCsv.source("fixture",vector.at("/pin/unitProfileRef"),"projection-1",
          (String)profile.metadata().get("delimiter"),raw);
      assertThat(source.at("/projection/header/0").asText()).isEqualTo(profile.columns().getFirst().name());
      assertThat(source.at("/observed/fileHash").asText()).isEqualTo("sha256:"+HexFormat.of().formatHex(
          java.security.MessageDigest.getInstance("SHA-256").digest(raw)));
      basis.set("source",source);
      var frozen=RowCsvFiles.freeze(basis,raw);
      RowCsvFiles.keys(basis,frozen.columns(),false);
      assertThat(frozen.columns().at("/url/0").asText()).isEqualTo("Città è"+sep+"😀\nqui");
      assertThat(frozen.columns().at("/url/1").isNull()).isTrue();
      if (reference==null) reference=frozen.columns();
      assertThat(frozen.columns()).isEqualTo(reference);
    }
  }

  private final ObjectNode vector;
  @Test void expiredReviewNextUsesTheBatchAndAStableFreshCommand() {
    var pin=vector.get("pin");
    var id=UUID.fromString(pin.get("practiceRef").asText());
    var unit=SourceUnitProfiles.Reference.parse(pin.get("unitProfileRef"));
    var batch=vector.at("/rounds/0/proposal/batchId").textValue();
    var expired=UUID.randomUUID();
    var step=RowCsvPractice.renewStep(id,pin.get("sourceId").asText(),batch,unit,4,expired);
    assertThat(step).containsEntry("contract","ouf.next-step.v1").containsEntry("action","CALL_TOOL")
        .containsEntry("tool","source.onboarding.review.prepare");
    JsonNode args=JSON.valueToTree(step.get("arguments"));
    assertThat(args.size()).isEqualTo(6);
    assertThat(args.get("analysisId").asText()).isEqualTo(batch);
    assertThat(args.get("onboardingVersionId")).isEqualTo(pin.get("practiceRef"));
    assertThat(args.get("unitProfileRef")).isEqualTo(pin.get("unitProfileRef"));
    assertThat(args.get("expectedVersion").asInt()).isEqualTo(4);
    assertThat(step).isEqualTo(RowCsvPractice.renewStep(id,pin.get("sourceId").asText(),batch,unit,4,expired));
    assertThat(step).isNotEqualTo(RowCsvPractice.renewStep(id,pin.get("sourceId").asText(),batch,unit,5,UUID.randomUUID()));
  }

  @Test void entireCsvReplyIsBoundedInUtf8() {
    var out=JSON.createObjectNode().put("x","è".repeat((MAX_BYTES-8)/2));
    assertThat(RowModelService.csvBytes(out)).hasSize(MAX_BYTES);
    out.put("version",1);
    assertThatThrownBy(()->RowModelService.csvBytes(out)).isInstanceOfSatisfying(
        it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(413));
  }

  RowCsvPracticeTest() throws Exception {
    var root=Path.of(Objects.requireNonNullElse(System.getenv("ROW_VECTOR_DIR"),"contracts/row-qualification"));
    vector=parse(Files.readAllBytes(root.resolve("csv-practice.json")));
    assertThat(hash(vector)).isEqualTo("sha256:6b1c1c81649f156e7446c4a4cd6418b5cf76ed8dc7eefc0faf596f8d2b7a96f3");
  }

  @Test void actualProducerAndConsumerAcrossChanges() {
    var pin=vector.get("pin");
    JsonNode prior=null;
    for (var round:vector.path("rounds")) {
      var proposal=round.get("proposal");
      var basis=proposal.get("basis");
      var source=basis.get("source");
      var bytes=vector.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8);
      assertThat(RowCsv.source(pin.get("sourceId").asText(),pin.get("unitProfileRef"),
          source.get("schemaVersion").asText(),source.at("/projection/delimiter").asText(),bytes)).isEqualTo(source);
      var actual=RowDraft.first(UUID.fromString(proposal.get("analysisId").asText()),pin,source,basis,prior);
      assertThat(actual).isEqualTo(basis);
      var columns=RowCsvFiles.columns(actual,bytes);
      RowCsvFiles.keys(actual,columns,false);
      assertThatThrownBy(()->RowCsv.page(actual,columns,hash(source),0,1,1)).hasMessage("ROW_SIZE");
      for (var page:round.path("pages")) {
        var request=page.get("request");
        assertThat(RowCsv.page(actual,columns,hash(source),request.path("offset").asInt(),request.path("limit").asInt()))
            .isEqualTo(page.get("response"));
      }
      prior=round.at("/callback/model");
      RowModel.validate(prior,round.at("/callback/manifest"));
    }
  }

  @Test void rejectsForgedServerFieldsAndChangedFile() {
    var proposal=vector.at("/rounds/0/proposal");
    ObjectNode basis=proposal.get("basis").deepCopy();
    var analysis=UUID.fromString(basis.path("analysisId").asText());
    var source=basis.get("source").deepCopy();
    for (String field:List.of("result","approval","attestations","grant","unknown")) {
      basis.putObject(field);
      assertThatThrownBy(()->RowDraft.first(analysis,vector.get("pin"),source,basis,null))
          .isInstanceOf(IllegalArgumentException.class);
      basis.remove(field);
    }
    ((ObjectNode)vector.get("pin")).put("fileHash",hash(basis));
    assertThatThrownBy(()->RowDraft.first(analysis,vector.get("pin"),source,basis,null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test void duplicateOrMissingKeyWaitsAndUnmappedKeyOrSilentExclusionFail() {
    var basis=vector.at("/rounds/0/proposal/basis");
    var columns=vector.at("/rounds/0/pages/0/response/columns");
    var key=basis.at("/plan/groups/0/key/0").asText();
    var values=(com.fasterxml.jackson.databind.node.ArrayNode)columns.get(key);
    for (var column:columns) ((com.fasterxml.jackson.databind.node.ArrayNode)column).add(column.get(0));
    int last=values.size()-1;
    assertThat(RowCsvFiles.outcome(RowCsvFiles.judged(basis,columns)).subList(0,1)).containsExactly("!KEY_REPEATED");
    assertThat(RowCsvFiles.outcome(RowCsvFiles.judged(basis,columns)).get(last)).isEqualTo("!KEY_REPEATED");
    values.set(last,JSON.nullNode());
    assertThat(RowCsvFiles.outcome(RowCsvFiles.judged(basis,columns)).get(last)).isEqualTo("!KEY_MISSING");
    ((ObjectNode)basis.at("/plan/leaves/0")).remove("target");
    assertThatThrownBy(()->RowCsvFiles.keys(basis,columns,false)).hasMessage("RECORD_KEY");
    ((ObjectNode)basis.at("/plan/groups/0")).put("action","EXCLUDE").remove(List.of("key","scope","classIri","reason"));
    assertThatThrownBy(()->RowSchema.V2.part("plan",basis.get("plan"))).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void dependentChangeRequiresRecheck() {
    var prior=vector.at("/rounds/0/callback/model");
    var next=vector.at("/rounds/1/proposal/basis");
    var leaves=next.at("/plan/leaves");
    ((ObjectNode)leaves.get(1)).putArray("dependsOn").add(leaves.get(0).get("field"));
    ((ObjectNode)next.at("/plan/change")).putArray("recheck").add(leaves.get(0).get("field"));
    assertThatThrownBy(()->RowModel.checkChange(next,prior)).hasMessage("RECHECK_DEPENDENCIES");
  }

  @Test void nodeKeyChangesInvalidateTheFieldsOfTheDependentNode() {
    var prior=vector.at("/rounds/0/callback/model");
    var next=vector.at("/rounds/1/proposal/basis");
    for (var model:List.of(prior,next)) {
      var plan=(ObjectNode)model.get("plan");
      var node=plan.withArray("nodes").addObject().put("id","child").put("parent","record").put("portion","")
          .put("reason","Dependent record");
      node.putArray("evidenceRefs").add(model.at("/evidence/0/id"));
      node.putArray("path").addObject().put("propertyIri","urn:test:child").put("classIri","urn:test:Class")
          .put("direction","FORWARD").put("optionalKey",false).putArray("key").add(plan.at("/leaves/0/field"));
      ((ObjectNode)plan.at("/leaves/1/target")).put("node","child");
    }
    ((ObjectNode)next.at("/plan/groups/0")).set("reason",prior.at("/plan/groups/0/reason"));
    var change=(ObjectNode)next.at("/plan/change");
    change.putArray("recheck").add(next.at("/plan/leaves/0/field"));
    change.put("previousBasisHash",RowModel.binding(prior).get("basisHash").asText());
    assertThatThrownBy(()->RowDraft.first(UUID.fromString(next.get("analysisId").asText()),vector.get("pin"),
        next.get("source"),next,prior)).hasMessage("RECHECK_DEPENDENCIES");
  }

  @Test void twoSourcesInOneTenantCannotExchangeTheirFrozenDocuments() {
    ObjectNode first=vector.at("/rounds/0/proposal/basis").deepCopy();
    ObjectNode second=first.deepCopy();
    var pin=vector.get("pin");
    UUID analysis=UUID.fromString(first.get("analysisId").asText());
    ((ObjectNode)second.get("source")).put("sourceId",UUID.randomUUID().toString());
    assertThatThrownBy(()->RowDraft.first(analysis,pin,first.get("source"),second,null)).hasMessage("ROW_PENDING_BASIS");
    assertThatThrownBy(()->RowDraft.first(analysis,pin,second.get("source"),first,null)).hasMessage("CSV_HASH");
  }

  @Test void approvalClosesDraftEvenOnCatalogChange() {
    assertThatThrownBy(()->RowCsvPractice.Phase.APPROVED.check(RowCsvPractice.Phase.STALE))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class);
  }

  @Test void draftAssessmentUsesScopeCredentialBeforeDispatch() {
    var semantic=new RowSemantic(null,"https://gateway.invalid/catalog","https://gateway.invalid/assess","","tenant");
    org.springframework.test.util.ReflectionTestUtils.setField(semantic,"v2",true);
    org.springframework.test.util.ReflectionTestUtils.setField(semantic,"assessmentDirectory","");
    // A draft never uses the per-source directory, even if a source identifier is present.
    assertThatThrownBy(()->semantic.assessCsv("tenant",(ObjectNode)vector.at("/rounds/0/proposal"),()->fail("sent")))
        .isInstanceOf(SecurityException.class);
  }

  @Test void rotationAndRevocationAreCheckedForEachDraftCallWithoutSending() throws Exception {
    var semantic=new RowSemantic(null,"https://gateway.invalid/catalog","https://gateway.invalid/assess","","tenant");
    var policy=org.mockito.Mockito.mock(it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry.class);
    var rsa=java.security.KeyPairGenerator.getInstance("RSA").generateKeyPair();
    var pub=Files.createTempFile(Path.of("target"),"csv-test-",".public");
    var token=Files.createTempFile(Path.of("target"),"csv-test-",".fixture");
    try {
      Files.writeString(pub,Base64.getEncoder().encodeToString(rsa.getPublic().getEncoded()));
      Map.of("v2",true,"assessmentCredential",token.toString(),"publicKey",pub.toString(),"gatewayIssuer","https://issuer.invalid",
          "gatewayAudience","gateway","workloadClient","worker","codelistUrl","https://gateway.invalid/codelist","grants",policy)
          .forEach((k,v)->org.springframework.test.util.ReflectionTestUtils.setField(semantic,k,v));
      var request=(ObjectNode)vector.at("/rounds/0/assessment");
      var source=request.at("/basis/source/sourceId").asText();
      var list=JSON.createObjectNode().put("sourceId",source);
      Runnable stop=()->{throw new IllegalStateException("before transport");};
      for (String scope:List.of(RowSemantic.ASSESS,RowSemantic.READ,RowSemantic.ASSESS)) {
        var claims=JSON.createObjectNode().put("scope",scope).put("sub","service").put("acr","1").put("azp","worker")
            .put("tenant_id","tenant").put("ouf_actor_type","SERVICE").put("aud","gateway").put("iss","https://issuer.invalid")
            .put("exp",java.time.Instant.now().plusSeconds(120).getEpochSecond());
        var encoder=Base64.getUrlEncoder().withoutPadding();
        String unsigned=encoder.encodeToString(canonical(JSON.createObjectNode().put("alg","RS256")).getBytes())+"."
            +encoder.encodeToString(canonical(claims).getBytes());
        var signer=java.security.Signature.getInstance("SHA256withRSA");
        signer.initSign(rsa.getPrivate());
        signer.update(unsigned.getBytes());
        Files.writeString(token,unsigned+"."+encoder.encodeToString(signer.sign()));
        if (scope.equals(RowSemantic.READ)) {
          assertThatThrownBy(()->semantic.assessCsv("tenant",request,stop)).isInstanceOf(SecurityException.class);
        } else {
          assertThatThrownBy(()->semantic.assessCsv("tenant",request,stop)).hasMessage("before transport");
          assertThatThrownBy(()->semantic.codelistCsv("tenant",list,stop)).hasMessage("before transport");
        }
      }
      org.mockito.Mockito.verify(policy,org.mockito.Mockito.times(4)).requireCsv(org.mockito.Mockito.any(),
          org.mockito.Mockito.eq(source),org.mockito.Mockito.eq(RowSemantic.ASSESS));
      org.mockito.Mockito.doThrow(new SecurityException()).when(policy).requireCsv(org.mockito.Mockito.any(),
          org.mockito.Mockito.eq(source),org.mockito.Mockito.eq(RowSemantic.ASSESS));
      assertThatThrownBy(()->semantic.codelistCsv("tenant",list,stop)).isInstanceOf(SecurityException.class);
    } finally { Files.deleteIfExists(pub); Files.deleteIfExists(token); }
  }

  @Test void credentialsAreBoundToOneSourceAndScope() {
    var jwt=org.springframework.security.oauth2.jwt.Jwt.withTokenValue("fixture").header("alg","RS256")
        .issuer("https://issuer.invalid").audience(List.of("gateway")).expiresAt(java.time.Instant.now().plusSeconds(120))
        .claim("tenant_id","tenant").claim("ouf_actor_type","SERVICE").claim("azp","worker")
        .claim("scope",RowSemantic.ASSESS).claim("source_id","source").build();
    assertThat(RowSemantic.matches(jwt,"https://issuer.invalid","gateway","worker","tenant",RowSemantic.ASSESS,"source")).isTrue();
    assertThat(RowSemantic.matches(jwt,"https://issuer.invalid","gateway","worker","tenant",RowSemantic.ASSESS,"other")).isFalse();
    assertThat(RowSemantic.matches(jwt,"https://issuer.invalid","gateway","worker","tenant",RowSemantic.READ,null)).isFalse();
  }

  @Test void catalogAndAssessmentsHaveSeparateDeadlinesRegardlessOfRowCount() {
    var url=java.net.URI.create("https://example.invalid");
    var third=JSON.createObjectNode();
    third.putArray("extensions").add(CodelistProfiles.V3);
    for(var body:java.util.Arrays.asList(null,RowSemantic.jointCatalogRequest(),third)) {
      assertThat(RowSemantic.request(url,"synthetic",body,"semantic",true,RowSemantic.READ).timeout())
          .contains(java.time.Duration.ofSeconds(40));
    }
    var proposal=JSON.createObjectNode();
    for(int count:List.of(1,100_000)) {
      proposal.withObject("/basis/source/observed").put("rowCount",count);
      assertThat(RowSemantic.request(url,"synthetic",proposal,"semantic",true,RowSemantic.ASSESS).timeout()).contains(java.time.Duration.ofSeconds(55));
    }
  }

  @Test void serviceHeadersAndSourceFence() {
    var request=RowSemantic.request(java.net.URI.create("https://example.invalid"),"synthetic",vector,"semantic",true,RowSemantic.ASSESS);
    assertThat(request.headers().firstValue("Idempotency-Key")).isEmpty();
    assertThat(RowControlGateway.readKey("CHECK",vector)).isNull();
    assertThat(RowControlGateway.readKey("DISTINCT",vector)).isNull();
    assertThat(RowSemantic.request(request.uri(),"synthetic",null,"semantic",true,RowSemantic.READ).bodyPublisher().orElseThrow().contentLength()).isZero();
    assertThat(RowSemantic.request(request.uri(),"synthetic",vector,"semantic",false,RowSemantic.ASSESS).headers().firstValue("Idempotency-Key")).isPresent();
    ObjectNode pin=vector.get("pin").deepCopy();
    var src=vector.at("/rounds/0/proposal/basis/source");
    String tenant=pin.get("tenant").asText();
    UUID practice=UUID.fromString(pin.get("practiceRef").asText()),asset=UUID.fromString(pin.get("assetId").asText());
    assertThat(RowCsvPractice.matchesPin(pin,src,tenant,practice,asset)).isTrue();
    var swapped=pin.deepCopy().put("sourceId",UUID.randomUUID().toString());
    assertThat(RowCsvPractice.matchesPin(swapped,src,tenant,practice,asset)).isFalse();
    pin.withArray("classifications").addObject().putObject("relation").putArray("values").add("private");
    var historical=RowCsvPractice.technicalPin(pin,false);
    assertThat(historical.get("classifications").isEmpty()).isTrue();
    assertThat(historical.has("accessPolicyRef")).isFalse();
    var controlled=RowCsvPractice.technicalPin(pin,true);
    assertThat(controlled.path("accessPolicyRef").textValue()).isEqualTo("urn:ouf:csv:access:v1");
    controlled.remove("accessPolicyRef");
    assertThat(controlled).isEqualTo(historical);
    assertThat(pin.has("accessPolicyRef")).isFalse();
    assertThat(pin.get("classifications").isEmpty()).isFalse();
  }
}
