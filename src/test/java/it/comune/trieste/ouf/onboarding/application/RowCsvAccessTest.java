package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RowCsvAccessTest {
  static final String POLICY="urn:ouf:csv:access:v1", DATASET="http://www.w3.org/ns/dcat#Dataset";
  final ObjectNode vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
  final ObjectNode basis=vector.at("/rounds/0/proposal/basis").deepCopy();
  final ObjectNode first=(ObjectNode)basis.at("/plan/leaves/0");
  RowCsvAccessTest() throws Exception { restrict(basis); }

  @Test void accessFromCorrectedProposalMatchesMcpEvenWhenClosingAll() throws Exception {
    var shared=RowCsvLocalKeyTest.vector("V3");
    var cmd=RowCsvAccess.parseCommand(canonical(shared.get("accessCommand")).getBytes(java.nio.charset.StandardCharsets.UTF_8),null);
    var plain=RowDraft.basis(shared.at("/revision1/model"));
    assertThat(hash(plain)).isEqualTo(shared.at("/accessRevision/originBasisHash").asText());
    assertThat(hash(RowCsvAccess.revise(plain,cmd,JSON.createObjectNode())))
        .isEqualTo(shared.at("/revision2/model/result/binding/basisHash").asText());

    var origin=new RowCsvSemanticFixture().real.put("revision",2);
    restrict(origin);
    origin.withObject("/plan/change").put("previousRevision",1).put("previousBasisHash",hash(plain));
    var previous=hash(shared.get("revision1"));
    var sent=origin.deepCopy();
    sent.set("source",CodelistChatProjection.source(origin.get("source")));
    sent.withObject("/plan/change").put("previousBasisHash",previous);
    CodelistPractice.reset(sent);
    var privateHash=hash(sent);
    RowCsvReaderBinding.references(sent);
    var opened=RowCsvAccess.revise(origin,cmd,JSON.createObjectNode());
    var expected=sent.deepCopy().put("revision",3L);
    expected.withObject("/plan").remove("change");
    var selected=(ObjectNode)expected.at("/plan/leaves/1");
    selected.put("dataAccessLabel","OPEN").put("accessReason","Apertura esplicita in THS.");
    assertThat(RowCsvAccess.proposalHash(origin,hash(sent),previous,cmd,opened)).isEqualTo(hash(expected));
    assertThatThrownBy(()->RowCsvAccess.proposalHash(origin,privateHash,previous,cmd,opened))
        .isInstanceOf(IllegalArgumentException.class);
    var correction=opened.deepCopy().put("revision",4);
    var change=correction.withObject("/plan/change").put("previousRevision",3)
        .put("previousBasisHash",hash(expected)).put("kind","ERROR");
    for (String key:List.of("fields","recheck")) change.putArray(key).add(opened.at("/plan/leaves/1/field"));
    change.putArray("newCollisions");
    CodelistPractice.previousBasis(correction,opened,hash(expected));
    RowModel.checkChange(correction,opened);

    var more=new RowCsvAccess.Command("",0,null,List.of(1,2),List.of());
    var both=RowCsvAccess.revise(opened,more,JSON.createObjectNode());
    expected.put("revision",4);
    ((ObjectNode)expected.at("/plan/leaves/2")).put("dataAccessLabel","OPEN").put("accessReason","Apertura esplicita in THS.");
    assertThat(RowCsvAccess.proposalHash(origin,hash(sent),previous,more,both)).isEqualTo(hash(expected));
    var close=new RowCsvAccess.Command("",0,null,List.of(),List.of());
    var closed=RowCsvAccess.revise(both,close,JSON.createObjectNode());
    var restricted=sent.deepCopy().put("revision",5);
    restricted.withObject("/plan").remove("change");
    assertThat(RowCsvAccess.proposalHash(origin,hash(sent),previous,close,closed)).isEqualTo(hash(restricted));
    assertThatThrownBy(()->RowCsvAccess.proposalHash(origin,hash(sent),hash(plain),cmd,opened))
        .isInstanceOf(IllegalArgumentException.class);
    var access=JSON.createObjectNode().put("originRevision",2).put("originBasisHash",hash(origin));
    access.putArray("openOrdinals");
    RowCsvAccess.checkRevision(origin,access,closed);
    assertThat(origin.at("/plan/change").isObject()).isTrue();
    var repinned=opened.deepCopy();
    RowCsvAccess.useCatalog(repinned,plain.get("catalog"));
    assertThat(RowCsvAccess.proposalHash(origin,hash(sent),previous,cmd,repinned))
        .isEqualTo(RowCsvAccess.proposalHash(origin,hash(sent),previous,cmd,opened));
  }

  static void restrict(ObjectNode model) {
    ((ObjectNode)model.at("/plan/roots")).put("dataset",DATASET);
    for(var leaf:model.at("/plan/leaves")) ((ObjectNode)leaf).put("policyRef",POLICY)
        .put("dataAccessLabel","RESTRICTED").put("accessReason","Riservata per difetto.");
  }
  ObjectNode propose() {
    return RowDraft.first(UUID.fromString(basis.get("analysisId").asText()),vector.get("pin"),basis.get("source"),basis,null);
  }
  @Test void chatRevisionsRestoreTheExactOwnerBasisBeforeVerification() {
    var source=basis.required("source");
    ObjectNode prior=null;
    String previousHash=null;
    for (var round:vector.required("rounds")) {
      ObjectNode proposal=round.required("proposal").deepCopy();
      var expected=proposal.withObject("/basis");
      restrict(expected);
      ((ObjectNode)expected.at("/evidence/0")).set("detail",source.at("/observed/fileHash"));
      if (prior!=null) expected.withObject("/plan/change").put("previousBasisHash",hash(prior));
      var sent=ChatUnitFixture.proposal(proposal).withObject("/basis");
      assertThat(sent.get("source").has("observed")).isFalse();
      assertThat(sent.at("/evidence/0").has("detail")).isFalse();
      if (prior!=null) sent.withObject("/plan/change").put("previousBasisHash",previousHash);
      var digest=hash(sent);
      RowCsvReaderBinding.restore(sent,source,null);
      if (prior!=null) CodelistPractice.previousHash(sent,prior,previousHash);
      prior=RowDraft.first(UUID.fromString(sent.required("analysisId").asText()),vector.required("pin"),source,sent,prior);
      assertThat(prior).isEqualTo(expected);
      assertThat(hash(prior)).isNotEqualTo(digest);
      previousHash=digest;
    }
  }

  @Test void restrictedProposalAndEvidence() {
    assertThat(propose()).isEqualTo(basis);
    assertThat(RowCsvFiles.columns(basis,vector.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8))).isNotEmpty();
  }
  @Test void datasetIsNotAPublishedTerm() {
    assertThat(new RowCsvTerms(basis,vector.get("pin")).request().get("terms").toString()).doesNotContain(DATASET);
    ((ObjectNode)basis.at("/plan/roots")).put("dataset","urn:wrong");
    assertThatThrownBy(this::propose).hasMessage("ROW_DATASET");
  }
  @ParameterizedTest
  @CsvSource({
      "liste,Modulo sigla voce",
      "decimali,Modulo peso sigla titolo",
      "attesa,Ente Modulo Punto codiceEnte gestitoDa nomeEnte presso sigla tono",
      "composizione,Ente Modulo Punto codicePunto gestitoDa nomePunto presso sigla tono",
      "numero,Modulo correlato peso sigla"
  })
  void commonCsvTermsWithAndWithoutPolicy(String example,String names) throws Exception {
    var model=parse(Files.readAllBytes(Path.of("contracts/ouf.row-model.v2/esempi",example+".json")));
    ((ObjectNode)model.get("source")).put("mode","CSV");
    ((ObjectNode)model.at("/plan/roots")).put("dataset",DATASET);
    var groups=((ObjectNode)model.get("plan")).withArray("groups");
    groups.addObject().put("action","INCLUDE").put("classIri","urn:example:Subgroup");
    groups.addObject().put("action","EXCLUDE").put("classIri","urn:example:Excluded");
    var expected=JSON.createArrayNode().add("urn:example:Subgroup");
    for (String name:names.split(" ")) expected.add("urn:fixture:prisma:"+name);
    if ("attesa".equals(example) || "composizione".equals(example))
      expected.add("urn:fixture:toni:blu").add("urn:fixture:toni:mappa").add("urn:fixture:toni:rosso");
    if ("liste".equals(example)) expected.add("urn:ns:dcterms:identifier");
    var controlled=model.deepCopy();
    restrict(controlled);
    for (var document:List.of(controlled,model)) {
      var terms=new RowCsvTerms(document,vector.get("pin")).request().get("terms");
      assertThat(terms).as("%s policy=%s",example,RowV2.columnPolicy(document)).isEqualTo(expected);
    }
  }

  @Test void staticCsvSchemaAndV1StillRequestTheDataset() {
    ObjectNode model=vector.at("/rounds/0/callback/model").deepCopy();
    ((ObjectNode)model.at("/plan/roots")).put("dataset",DATASET);
    var pin=vector.get("pin");
    ObjectNode staticPin=pin.deepCopy();
    staticPin.remove("practiceRef");
    var dataset=model.at("/plan/roots/dataset");
    assertThat(new RowCsvTerms(model,staticPin).request().get("terms")).contains(dataset);
    model.put("contract","ouf.row-model.v1");
    assertThat(new RowCsvTerms(model,pin).request().get("terms")).contains(dataset);
    model.put("contract",RowV2.CONTRACT);
    ((ObjectNode)model.get("source")).put("mode","SCHEMA");
    assertThat(new RowCsvTerms(model,pin).request().get("terms")).contains(dataset);
  }

  @Test void noOpenFromMcpEvenWithTheRightReason() {
    first.put("dataAccessLabel","OPEN").put("accessReason","Apertura esplicita in THS.");
    assertThatThrownBy(this::propose).isInstanceOf(SecurityException.class);
  }
  @Test void unsupportedEvenIfExcludedAndNoPartialPolicy() {
    var last=(ObjectNode)basis.at("/plan/leaves").get(basis.at("/plan/leaves").size()-1);
    last.put("action","EXCLUDE");
    for(String label:List.of("PERSONAL","SENSITIVE","ANONYMOUS")) {
      last.put("dataAccessLabel",label);
      assertThatThrownBy(this::propose).hasMessage("CSV_ACCESS_LABEL_UNSUPPORTED");
    }
    last.remove("policyRef");
    assertThatThrownBy(this::propose).hasMessage("ACCESS_POLICY_REQUIRED");
  }
  RowCsvAccess.Command selection(List<Integer> open,List<Integer> checked) {
    return new RowCsvAccess.Command(hash(basis),4,UUID.randomUUID(),open,checked);
  }

  @Test void contract129BeforeDatasetReplacement() throws Exception {
    var model=(ObjectNode)parse(Files.readAllBytes(Path.of("contracts/ouf.row-model.v2/casi-riferimento/esclusione.json"))).get("model");
    var original=RowDraft.basis(model).put("revision",1);
    restrict(original);
    var mixed=RowCsvAccess.revise(original,selection(List.of(1),List.of()),JSON.createObjectNode());
    assertThat(mixed.at("/plan/leaves/1/dataAccessLabel").asText()).isEqualTo("OPEN");
    assertThat(mixed.at("/plan/leaves/2/dataAccessLabel").asText()).isEqualTo("RESTRICTED");
    assertThatThrownBy(()->RowCsvAccess.revise(original,selection(List.of(2),List.of()),JSON.createObjectNode()))
        .hasMessage("CSV_ACCESS_SELECTION_INVALID");
    var closed=RowCsvAccess.revise(mixed,selection(List.of(),List.of()),JSON.createObjectNode());
    assertThat(closed.get("plan")).isEqualTo(original.get("plan"));
    assertThat(closed.path("revision").asInt()).isEqualTo(3);
    assertThat(hash(original.get("source"))).isEqualTo("sha256:b48a88b339fb9df8481c3bd35834ee7626735b8905dbcb8007e912656739bf30");
    // Only the historical hash oracle uses the former root.
    for (var b:List.of(original,mixed)) ((ObjectNode)b.at("/plan/roots")).put("dataset","urn:ns:dcat:Dataset");
    assertThat(hash(original.get("plan"))).isEqualTo("sha256:ca45c0a0979b7d856453be22d7895828f3de47cdc99302aaf5d27e2a3571c7b9");
    assertThat(hash(original)).isEqualTo("sha256:6bdfb36a9cea1e1747dc04a34393ad78c226865e46dbb57a4a976a6b47f83b29");
    assertThat(hash(mixed.get("plan"))).isEqualTo("sha256:ddb294e47ee81a9a54a39cb4840a2b60480ff48ef7f772976965a2d524871441");
    assertThat(hash(mixed)).isEqualTo("sha256:48107e16a2c5287532fd2135b563a9767726f0be789483ad1f5f13a704c12124");
  }

  @Test void closedCommandAndPersonalCheck() {
    var body=JSON.createObjectNode().put("configurationHash",hash(basis)).put("expectedVersion",4)
        .put("commandKey",UUID.randomUUID().toString());
    var warning=JSON.createObjectNode().put("titolo","Recapito");
    for (var list:List.of(List.of(1,1),List.of(1,0),List.of(-1),List.of("1"),List.of(1.0))) {
      body.set("openOrdinals",JSON.valueToTree(list));
      assertThatThrownBy(()->RowCsvAccess.parseCommand(JSON.writeValueAsBytes(body),null)).hasMessage(RowV2.INVALID_SELECTION);
    }
    body.putArray("openOrdinals").add(1);
    var bytes=body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertThatThrownBy(()->RowCsvAccess.revise(basis,RowCsvAccess.parseCommand(bytes,null),warning)).hasMessage(RowCsvAccess.PERSONAL);
    var valid=RowCsvAccess.parseCommand(bytes,"1");
    assertThat(RowCsvAccess.revise(basis,valid,warning).at("/plan/leaves/1/dataAccessLabel").asText()).isEqualTo("OPEN");
    ((ObjectNode)basis.at("/plan/leaves/1")).putArray("dependsOn").add("sigla");
    assertThatThrownBy(()->RowCsvAccess.revise(basis,valid,warning)).hasMessage(RowV2.INVALID_SELECTION);
    body.put("unexpected",true);
    assertThatThrownBy(()->RowCsvAccess.parseCommand(JSON.writeValueAsBytes(body),null)).hasMessage(RowV2.INVALID_SELECTION);
    assertThatThrownBy(()->RowCsvAccess.parseCommand(new byte[16385],null)).hasMessage(RowV2.INVALID_SELECTION);
  }

  @Test void datesKeepReviewWithoutFalsePhoneLabels() {
    assertThat(RowCsvAccess.warning("campo",List.of("2024-02-29","n.d.").iterator())).doesNotContain("telefono");
    assertThat(RowCsvAccess.warning("campo",List.of("2024-02-29","3331234567").iterator())).contains("telefono");
    var dates=List.of("2024-02-29","31/12/2025","01-01-2026");
    assertThat(RowCsvAccess.warning("campo",dates.iterator())).isNotBlank().doesNotContain("telefono");
    assertThat(RowCsvAccess.warning("telefono",dates.iterator())).contains("intestazione");
    assertThat(RowCsvAccess.warning("data_apertura",List.of("2024-02-29","3331234567").iterator())).contains("telefono");
    // Dates that do not exist, dates with their time, or next to a text, are not phones. They still ask for a review.
    for (String other:List.of("testo","2025-02-29","31/02/2021","01/03/2026 10:15+01:00","01-03-2026 10:15:30","2026-03-12T10:15:30.123Z"))
      assertThat(RowCsvAccess.warning("data_installazione",List.of("2024-02-29",other,"").iterator()))
          .isEqualTo("Verifica che le date non siano dati personali.");
    assertThat(RowCsvAccess.warning("campo",List.of("01-03-2026 10:15:30").iterator())).startsWith("Verifica che le date");
    assertThat(RowCsvAccess.warning("campo",List.of("2024-02-29","a@b.it").iterator())).contains("posta");
  }

  @Test void udpSignalsInText() throws Exception {
    var file=Path.of("contracts/row-qualification/open-data-signals.tsv");
    var labels=Map.of("TAX_CODE","Possibile codice fiscale.","IBAN","Possibile IBAN.");
    var digest=java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
    assertThat(HexFormat.of().formatHex(digest)).isEqualTo("c5a72b9e157e8dc302704e69592347a56e72d969fb61a6d242221387d263c4c6");
    for(String line:Files.readAllLines(file).stream().skip(1).toList()) {
      var pair=line.split("\t",2);
      var warning=RowCsvAccess.warning("campo",List.of(pair[1]).iterator());
      // Open data has no phone signal (D-252). At upload a phone still proposes a reserved column.
      if(pair[0].equals("NONE")) assertThat(warning).as(pair[1]).isEqualTo(
          RowCsvSignals.isPhone(pair[1])?"Possibile numero di telefono.":null);
      else assertThat(warning).as(pair[1]).isEqualTo(labels.get(pair[0]));
    }
    var values=java.util.stream.IntStream.range(0,100000)
        .mapToObj(i->i==99999?"nota: ZZZXXX00A00Z000Q":"oggetto "+i);
    assertThat(RowCsvAccess.warning("campo",values.iterator())).isEqualTo(labels.get("TAX_CODE"));
  }

  @Test void uploadStillRecognizesPhonesAndTellsThemFromDates() {
    for(String phone:List.of("chiamare +39 300 000 0000.","tel. 300 000\u200b0000","chiamare 040 0000000 dal 12/03/2026",
        "02-12-345678","03-12-34567"))
      assertThat(RowCsvAccess.warning("campo",List.of(phone).iterator())).as(phone).isEqualTo("Possibile numero di telefono.");
    for(String other:List.of("x3000000000y","123456789","2026-03-12","12/03/2026","09.11.2026 10:15:30-0230","32/13/2026",
        "12-34-5678","29/02/2026","2019-13-45","5-3-2019","01.13.2026"))
      assertThat(RowCsvAccess.warning("campo",List.of(other).iterator())).as(other)
          .isIn(null,"Verifica che le date non siano dati personali.");
  }

  @Test void signalsNeverReturnValues() {
    for (String value:List.of("utente@example.invalid","RSSMRA80A01H501U","IT60X0542811101000000123456","Mario Rossi","+39 333 1234567"))
      assertThat(RowCsvAccess.warning("campo",List.of(value).iterator())).isNotBlank().doesNotContain(value);
    assertThat(RowCsvAccess.warning("codiceFiscale",Collections.emptyIterator())).isNotBlank();
    assertThat(RowCsvAccess.warning("titolo",List.of("Luce","Ombra").iterator())).isNull();
  }

  @Test void theNameSignalCountsTheValuesWithThatShape() {
    assertThat(RowCsvAccess.warning("campo",List.of("Mario Rossi","Luce","","Anna Verdi").iterator()))
        .isEqualTo("Possibile nome e cognome. Valori diversi con questa forma: 2 su 3.");
    // A stronger signal is never hidden by the first name found.
    assertThat(RowCsvAccess.warning("campo",List.of("Mario Rossi","utente@example.invalid").iterator())).contains("posta");
    assertThat(RowCsvAccess.warning("campo",List.of("Mario Rossi","3331234567").iterator())).contains("telefono");
    assertThat(RowCsvAccess.warning("campo",List.of("2024-02-29","Mario Rossi").iterator())).contains("nome e cognome");
  }

  // Only a closed official list can tell that a value is not a person, and only for the values it recognizes.
  @Test void valuesRecognizedByAnOfficialListNeedNoNameSignal() {
    var warnings=JSON.createObjectNode().put("a","Possibile nome e cognome. Valori diversi con questa forma: 40 su 100.")
        .put("b","Possibile nome e cognome.").put("c","Possibile numero di telefono.").put("d","L’intestazione suggerisce un dato personale.");
    var before=warnings.deepCopy();
    for (String known:List.of("matched","positive")) {
      var all=JSON.createArrayNode();
      for (String field:List.of("a","b","c","d")) all.addObject().put("field",field).putObject("distinct").put("total",101).put(known,100).put("missing",1);
      assertThat(RowCsvAccess.unrecognized(warnings,all)).isEqualTo(before.deepCopy().without(List.of("a","b")));
      var some=JSON.createArrayNode();
      some.addObject().put("field","a").putObject("distinct").put("total",100).put(known,90).put("missing",0);
      some.addObject().put("field","b").putObject("distinct").put("total",100).put(known,0).put("missing",0);
      assertThat(RowCsvAccess.unrecognized(warnings,some)).isEqualTo(before.deepCopy()
          .put("a","Possibile nome e cognome fra i valori che l’elenco ufficiale non riconosce: 10 valori diversi su 100."));
    }
    assertThat(RowCsvAccess.unrecognized(warnings,JSON.createArrayNode())).isEqualTo(before);
    assertThat(warnings).isEqualTo(before);
  }

  @Test void onlyAnActualAccessChangeDropsThePreviousCorrection() {
    ObjectNode corrected=vector.at("/rounds/1/proposal/basis").deepCopy();
    restrict(corrected);
    var empty=JSON.createObjectNode();
    assertThat(RowCsvAccess.revise(corrected,selection(List.of(),List.of()),empty)).isSameAs(corrected);
    var third=RowCsvAccess.revise(corrected,selection(List.of(1),List.of()),empty);
    assertThat(third.path("revision").asInt()).isEqualTo(3);
    assertThat(third.path("plan").has("change")).isFalse();
    assertThat(corrected.at("/plan/change/previousRevision").asInt()).isOne();
  }

  static void link(ObjectNode model) {
    ((ObjectNode)model.at("/plan/leaves/1/target")).put("node","detail");
    var node=model.withArray("/plan/nodes").addObject()
        .put("id","detail").put("parent","record").put("portion","").put("reason","Dettaglio");
    node.putArray("evidenceRefs").add("file");
    node.putArray("path").addObject().put("propertyIri","urn:link").put("direction","FORWARD")
        .put("classIri",model.at("/plan/roots/record").asText()).put("optionalKey",false).putArray("key");
  }

  @ParameterizedTest
  @CsvSource({"false,false,false","false,false,true","false,true,false","false,true,true",
              "true,false,false","true,false,true","true,true,false","true,true,true"})
  void linkMatrix(boolean key,boolean columns,boolean confirmed) {
    link(basis);
    var detail=(ObjectNode)basis.at("/plan/leaves/1");
    if (key) first.put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON);
    if (columns) detail.put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON);
    assertThat(RowCsvLinks.labels(basis,confirmed)).containsOnly(
        entry("urn:link",key && columns && confirmed?"OPEN":"RESTRICTED"));
  }

  @ParameterizedTest
  @CsvSource({"true,false,true,OPEN","false,false,true,RESTRICTED","true,true,true,OPEN",
              "false,true,true,RESTRICTED","true,false,false,RESTRICTED"})
  void localKeyLinks(boolean nameOpen,boolean mixed,boolean confirmed,String expected) {
    link(basis);
    var code=first.deepCopy().put("field","internal");
    code.withObject("/target").put("role","LOCAL_KEY").remove("propertyIri");
    basis.withArray("/plan/leaves").add(code);
    var key=basis.withArray("/plan/groups/0/key").removeAll().add("internal");
    if (mixed) key.add("sigla");
    if (nameOpen) first.put("dataAccessLabel","OPEN");
    ((ObjectNode)basis.at("/plan/leaves/1")).put("dataAccessLabel","OPEN");
    assertThat(RowCsvLinks.labels(basis,confirmed)).containsOnly(entry("urn:link",expected));
    assertThat(RowCsvLinks.choices(basis)).containsExactly(new RowCsvLinks.Choice(
        Set.of("titolo"),Set.of(),!nameOpen));
    // With and without a key in the same file nothing is open.
    ObjectNode other=basis.at("/plan/groups/0").deepCopy();
    other.put("id","other").putArray("key");
    basis.withArray("/plan/groups").add(other);
    assertThat(RowCsvLinks.labels(basis,true)).containsValue("RESTRICTED");
    basis.withArray("/plan/groups").removeAll();
    assertThat(RowCsvLinks.labels(basis,true)).containsValue("RESTRICTED");
  }

  /** The page of the published data says why, with the same calculation as the card. */
  @Test void publicColumnsThatStayOutSayWhy() {
    link(basis);
    var titolo=(ObjectNode)basis.at("/plan/leaves/1");
    assertThat(RowCsvLinks.outside(basis,true)).as("a reserved column is not missing").isEmpty();
    assertThat(RowCsvLinks.readWithRow(basis,true)).as("nor can everybody read it").isEmpty();
    titolo.put("dataAccessLabel","OPEN");
    for (boolean confirmed:new boolean[]{false,true})
      assertThat(RowCsvLinks.outside(basis,confirmed)).containsExactly(new RowCsvPractice.Outside("detail",List.of("titolo"),
          RowCsvPractice.Reason.RESERVED,List.of(),true));
    // The code that tells the rows apart may stay reserved: another public column of the row is enough.
    basis.withArray("/plan/leaves").add(first.deepCopy().put("field","nome").put("dataAccessLabel","OPEN"));
    assertThat(RowCsvLinks.outside(basis,true)).isEmpty();
    basis.withArray("/plan/leaves").remove(basis.at("/plan/leaves").size()-1);
    first.put("dataAccessLabel","OPEN");
    assertThat(RowCsvLinks.outside(basis,true)).isEmpty();
    assertThat(RowCsvLinks.readWithRow(basis,true)).containsOnlyKeys("detail");
    assertThat(RowCsvLinks.readWithRow(basis,false)).isEmpty();
    assertThat(RowCsvLinks.outside(basis,false)).containsExactly(new RowCsvPractice.Outside("detail",List.of("titolo"),
        RowCsvPractice.Reason.APPROVED,List.of(),false));
    // Rows without a code are told apart by ouf: their links follow the same public columns.
    var key=basis.withArray("/plan/groups/0/key").removeAll();
    assertThat(RowCsvLinks.outside(basis,true)).isEmpty();
    key.add("absent");
    assertThat(RowCsvLinks.outside(basis,true)).containsExactly(new RowCsvPractice.Outside("detail",List.of("titolo"),
        RowCsvPractice.Reason.UNLINKED,List.of(),false));
  }

  /** UDP asks for these rights before it shows a linked object: without one of them it hides it. */
  @Test void everyLinkedObjectSaysWhichRightsShowIt() {
    link(basis);
    first.put("dataAccessLabel","OPEN");
    var detail=(ObjectNode)basis.at("/plan/leaves/1");
    detail.put("dataAccessLabel","OPEN");
    var text=Set.of("urban.relationship.read","urban.object.read");
    var point=Set.of("urban.relationship.read","urban.object.read","urban.geometry.read");
    assertThat(RowCsvLinks.readWithRow(basis,true)).containsOnly(entry("detail",text));
    detail.putObject("constructor").put("constructorId","TEXT_JOIN_V1");
    assertThat(RowCsvLinks.readWithRow(basis,true)).containsOnly(entry("detail",text));
    detail.withObject("/constructor").put("constructorId","POINT_FROM_LAT_LON_V1");
    assertThat(RowCsvLinks.readWithRow(basis,true)).containsOnly(entry("detail",point));
    // What is reached through an object with a point needs the same right.
    var inner=(ObjectNode)basis.at("/plan/nodes/0").deepCopy();
    basis.withArray("/plan/nodes").add(inner.put("id","inner").put("parent","detail"));
    ((ObjectNode)inner.at("/path/0")).put("propertyIri","urn:inner");
    var name=first.deepCopy().put("field","via");
    name.withObject("/target").put("role","PROPERTY").put("node","inner").put("propertyIri","urn:via");
    basis.withArray("/plan/leaves").add(name);
    assertThat(RowCsvLinks.readWithRow(basis,true)).containsOnly(entry("detail",point),entry("inner",point));
  }

  @Test void sharedIriDependenciesAndMixedKeys() {
    link(basis);
    var model=RowCsvAccess.revise(basis,selection(List.of(0,1),List.of()),JSON.createObjectNode());
    var other=first.deepCopy().put("field","extra");
    model.withArray("/plan/leaves").add(other);
    var detail=(ObjectNode)model.at("/plan/leaves/1");
    detail.withArray("dependsOn").add("extra");
    assertThat(RowCsvLinks.labels(model,true)).containsValue("RESTRICTED");
    detail.withArray("dependsOn").removeAll();
    assertThat(RowCsvLinks.labels(model,true)).containsValue("OPEN");
    other.withObject("/target").put("role","LOCAL_KEY").remove("propertyIri");
    model.withArray("/plan/groups/0/key").add("extra");
    assertThat(RowCsvLinks.labels(model,true)).containsValue("OPEN");
    ((ObjectNode)model.at("/plan/leaves/0")).put("dataAccessLabel","RESTRICTED");
    var name=first.deepCopy().put("field","nome").put("dataAccessLabel","OPEN");
    model.withArray("/plan/leaves").add(name);
    assertThat(RowCsvLinks.labels(model,true)).containsValue("OPEN");
    name.put("dataAccessLabel","RESTRICTED");
    assertThat(RowCsvLinks.labels(model,true)).containsValue("RESTRICTED");
    ((ObjectNode)model.at("/plan/leaves/0")).put("dataAccessLabel","OPEN");
    model.withArray("/plan/groups/0/key").remove(1);
    var sibling=(ObjectNode)model.at("/plan/nodes/0").deepCopy();
    model.withArray("/plan/nodes").add(sibling.put("id","second"));
    sibling.withObject("/path/0").put("direction","INVERSE");
    other.withObject("/target").put("role","PROPERTY").put("node","second").put("propertyIri","urn:other");
    assertThat(RowCsvLinks.labels(model,true)).containsOnly(entry("urn:link","RESTRICTED"));
  }

  /** The page reads the same cases (csv-execution.test.cjs). */
  @Test void linkRulesSharedWithThePage() throws Exception {
    for (var example:JSON.readTree(Files.readAllBytes(Path.of("src/test/resources/csv-links-choices.json")))) {
      var model=JSON.createObjectNode();
      model.putObject("source").put("mode","CSV");
      model.set("plan",example.get("plan"));
      var expected=new ArrayList<RowCsvLinks.Choice>();
      for (var choice:example.get("choices"))
        expected.add(new RowCsvLinks.Choice(RowModel.strings(choice.get("fields")),RowModel.strings(choice.get("missing")),
            choice.get("local").booleanValue()));
      assertThat(RowCsvLinks.choices(model)).as(example.get("name").asText()).isEqualTo(expected);
    }
  }

  @Test void accessTransition() {
    RowCsvPractice.Phase.IN_REVIEW.check(RowCsvPractice.Phase.VERIFYING);
  }
}
