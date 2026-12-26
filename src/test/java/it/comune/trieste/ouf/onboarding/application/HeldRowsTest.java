package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowV2ContractTest.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The cases of ouf.held-rows.v1, with the same names and numbers in Ingestion, UDP and Onboarding. */
class HeldRowsTest {
  /** What stays still in the lot, and what the person who can read everything is told. */
  record Case(int good,int rows,int withoutId,boolean complete,List<String> ids,List<String> excluded,String sentence) {}
  record Invalid(ObjectNode event,String code) {}

  private static final String ONE="<p>Aggiornamento concluso. 1 riga è in quarantena perché contiene errori. "
      +"Se quell’oggetto era già pubblicato e nessuno lo ha ritirato, resta visibile la sua ultima versione valida. "
      +"Quando la fonte la manderà corretta entrerà da sola.";
  private static final String PRUDENCE=" Per prudenza restano visibili anche gli oggetti pubblicati che oggi non sono arrivati, "
      +"salvo quelli esclusi da una regola, ritirati o cancellati: alcuni potrebbero non esistere più.</p>";
  private static String many(int rows) {
    return "<p>Aggiornamento concluso. "+rows+" righe sono in quarantena perché contengono errori. "
        +"Se quegli oggetti erano già pubblicati e nessuno li ha ritirati, resta visibile la loro ultima versione valida. "
        +"Quando la fonte le manderà corrette entreranno da sole.";
  }

  static final Map<String,Case> CASES=new LinkedHashMap<>();
  static {
    CASES.put("C1",new Case(2,1,0,true,List.of("A-3"),List.of(),ONE+"</p>"));
    CASES.put("C3",new Case(3,0,0,true,List.of(),List.of(),"Rapporto del lotto"));
    CASES.put("C5",new Case(1,1,1,true,List.of(),List.of(),ONE+" Di 1 riga non si capisce a quale oggetto si riferisce."+PRUDENCE));
    CASES.put("C6",new Case(1,1,1,true,List.of(),List.of("A-2"),
        ONE+" Di 1 riga non si capisce a quale oggetto si riferisce."+PRUDENCE));
    CASES.put("C10",new Case(2,3,0,true,List.of("A-3"),List.of(),many(3)+"</p>"));
    CASES.put("C12",new Case(1,10_001,0,false,IntStream.range(0,10_000).mapToObj(i->"F-"+i).toList(),List.of(),
        many(10_001)+PRUDENCE));
    CASES.put("two without id",new Case(1,2,2,true,List.of(),List.of(),
        many(2)+" Di 2 righe non si capisce a quali oggetti si riferiscono."+PRUDENCE));
  }

  static final String REF;
  private static final ObjectNode BUNDLE,OUTCOME;
  static {
    try {
      BUNDLE=fixture("esempi/bundle-attesa");
      OUTCOME=fixture("esempi/esito");
      REF=BUNDLE.at("/scope/bundleRef").asText();
    } catch (Exception missing) { throw new ExceptionInInitializerError(missing); }
  }

  private static String fingerprint(String tenant,String source,String type,String id) {
    return hash(JSON.createArrayNode().add(tenant).add(source).add(type).add(id));
  }

  static ObjectNode outcome(String name) {
    var expected=CASES.get(name);
    var event=OUTCOME.deepCopy();
    var lot=(ObjectNode)event.get("lot");
    for (String key:List.of("lotId","ingestionRunId")) lot.put(key,UUID.nameUUIDFromBytes((key+name).getBytes()).toString());
    lot.put("sequenceNo",new ArrayList<>(CASES.keySet()).indexOf(name)+1);
    event.put("rows",expected.good+expected.rows+expected.excluded.size()).put("represented",expected.good);
    var reasons=event.putArray("excluded");
    if (expected.rows>0) reasons.addObject().put("reason","QUARANTINE_ROW_VALUE").put("count",expected.rows);
    if (!expected.excluded.isEmpty()) reasons.addObject().put("reason","RULE").put("count",expected.excluded.size());
    var held=event.putObject("heldRows").put("contract","ouf.held-rows.v1").put("rows",expected.rows)
        .put("withoutId",expected.withoutId).put("complete",expected.complete);
    var scope=lot.get("scope");
    for (var list:List.of(Map.entry("ids",expected.ids),Map.entry("excludedIds",expected.excluded))) {
      var array=held.putArray(list.getKey());
      list.getValue().stream().map(id->fingerprint(scope.get("tenant").asText(),scope.get("sourceId").asText(),
          scope.get("typeCode").asText(),id)).sorted().forEach(array::add);
    }
    sign(event);
    return event;
  }

  private static Invalid wrong(String name,String code,Consumer<ObjectNode> change) {
    var event=outcome(name);
    change.accept(event);
    sign(event);
    return new Invalid(event,code);
  }
  private static ObjectNode held(ObjectNode event) { return (ObjectNode)event.get("heldRows"); }
  private static String digest(char c) { return "sha256:"+String.valueOf(c).repeat(64); }

  static Map<String,Invalid> invalid() {
    var all=new LinkedHashMap<String,Invalid>();
    String schema="OUTCOME_SCHEMA", rows="OUTCOME_ROWS";
    all.put("absent",wrong("C1",schema,e->e.remove("heldRows")));
    all.put("null",wrong("C1",schema,e->e.putNull("heldRows")));
    all.put("other contract",wrong("C1",schema,e->held(e).put("contract","ouf.held-rows.v2")));
    all.put("unknown property",wrong("C1",schema,e->held(e).put("note","x")));
    all.put("missing property",wrong("C1",schema,e->held(e).remove("excludedIds")));
    all.put("identifier in clear",wrong("C1",schema,e->held(e).putArray("ids").add("A-3")));
    all.put("number as text",wrong("C1",schema,e->held(e).put("rows","1")));
    all.put("not in order",wrong("C10",schema,e->held(e).putArray("ids").add(digest('b')).add(digest('a'))));
    all.put("twice",wrong("C10",schema,e->held(e).putArray("ids").add(digest('a')).add(digest('a'))));
    all.put("held and excluded",wrong("C10",schema,e->{
      held(e).put("withoutId",1).putArray("ids").add(digest('a'));
      held(e).putArray("excludedIds").add(digest('a'));
    }));
    all.put("too many",wrong("C12",schema,e->held(e).withArray("ids").add(digest('f'))));
    all.put("too many in two lists",wrong("C12",rows,e->held(e).putArray("excludedIds").add(digest('f'))));
    all.put("other count",wrong("C1",rows,e->held(e).put("rows",2)));
    all.put("more without id than rows",wrong("C5",rows,e->held(e).put("withoutId",2)));
    all.put("more ids than rows",wrong("C1",rows,e->held(e).put("withoutId",1)));
    all.put("excluded without a reason",wrong("C6",rows,e->{
      held(e).put("withoutId",0);
    }));
    // Another row of the lot carries these objects: nothing of them stands still.
    for (String reason:List.of("QUARANTINE_DUPLICATE_OBJECT","QUARANTINE_OLDER_OBJECT"))
      all.put(reason,wrong("C1",rows,e->((ObjectNode)e.at("/excluded/0")).put("reason",reason)));
    return all;
  }

  @Test void theFingerprintIsTheOneOfTheContract() {
    Map.of("A-1","d88d9b428ed26c47b6c92883b5488bcae830b9f824bb1cc79c7c29f6c71503d9",
        "A-2","5444a9802322e6323e881241383f7db1232b6fd7abb8d5a675ad135ab67120e9",
        "A-3","fdfd2714f33cb687f3c06bbef3e49185a3d315e4860d80c9b686c0207d86f443",
        "Perch\u00e9/7","187682144bd368c56dae41dd341409e559ca5ce899e9c2d5f1506ee8d303d446")
        .forEach((id,expected)->assertThat(fingerprint("comune-prova","fonte-prova","PraticaProva",id)).isEqualTo("sha256:"+expected));
  }

  @Test void theSharedCasesAreAccepted() {
    for (String name:CASES.keySet()) LotOutcome.validate(outcome(name),BUNDLE);
  }

  @Test void whatDoesNotAddUpIsRefused() {
    invalid().forEach((name,wrong)->assertThatThrownBy(()->LotOutcome.validate(wrong.event(),BUNDLE)).as(name)
        .isInstanceOf(IllegalArgumentException.class));
  }

  @Test void aFileNeverCarriesThem() {
    var file=BUNDLE.deepCopy();
    ((ObjectNode)file.get("source")).put("mode","CSV");
    assertThatThrownBy(()->LotOutcome.envelope(outcome("C3"),file)).hasMessage("OUTCOME_SCHEMA");
    LotOutcome.envelope(OUTCOME.deepCopy(),file);
  }

  @Test void theFieldIsUnderTheSignature() {
    var event=outcome("C1");
    held(event).put("complete",false);
    assertThatThrownBy(()->LotOutcome.validate(event,BUNDLE)).hasMessage("OUTCOME_HASH");
  }
}
