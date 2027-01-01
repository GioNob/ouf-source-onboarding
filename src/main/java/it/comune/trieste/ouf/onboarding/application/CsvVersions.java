package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** From the choice of the list to the version that the person approves. Without the switch nothing of this exists. */
@Service
@ConditionalOnProperty(name="ouf.onboarding.row-model.csv-version-enabled",havingValue="true")
final class CsvVersions {
  final CsvComparisons comparisons;
  private final CsvVersionDestinations destinations;
  /** The same value as in Ingestion. The versions of a list keep that of the first one. */
  @Value("${ouf.onboarding.row-model.csv-partition-key:part-0}") private String partition="part-0";

  CsvVersions(CsvComparisons comparisons,CsvVersionDestinations destinations) {
    this.comparisons=comparisons;
    this.destinations=destinations;
  }

  record Owner(String tenant,String issuer,String subject) {}

  /** What the approval, the package and the installation carry of a comparison. */
  record Version(ObjectNode pin,ObjectNode asset,String type,JsonNode result) {
    /** The numbers for the page of the person, without the plan and the digests. */
    ObjectNode card() {
      var out=JSON.createObjectNode().put("mode",pin.get("mode").asText()).put("uncertain",result.required("uncertain").asLong())
          .put("confirmReplacement",pin.path("confirmReplacement").asBoolean())
          .put("expiresAt",result.required("expiresAt").asText());
      out.set("counts",result.required("counts"));
      return out;
    }
  }

  static boolean replaces(JsonNode opening) {
    return opening!=null && "REPLACE".equals(opening.at("/destination/mode").textValue());
  }

  JsonNode destinations(it.comune.trieste.ouf.authorization.PrincipalContext actor) { return destinations.chat(actor); }

  Optional<CsvIdentityPlan.Base> latest(Owner owner,String source) { return destinations.latest(owner,source); }

  static final String BASE_CHANGED="L’elenco è cambiato nel frattempo. Ricarica il file, rifai il confronto e approva le differenze.";

  void current(Owner owner,JsonNode opening) {
    if(replaces(opening)) {
      var destination=opening.get("destination");
      if(latest(owner,destination.required("sourceId").textValue()).isEmpty()) throw new IllegalArgumentException("CSV_BASE_CHANGED");
      base(owner,destination);
    }
  }

  /** The published version that the person wants to replace, still the current one. */
  CsvIdentityPlan.Base base(Owner owner,JsonNode destination) {
    return destinations.base(owner,destination).orElseThrow(()->new DomainFailure(
        org.springframework.http.HttpStatus.CONFLICT,"CSV_BASE_CHANGED",BASE_CHANGED));
  }

  /**
   * Ask UDP what changes. Every repetition is a look at the same comparison, also after a restart. Empty until UDP has
   * confirmed the generation of the published version: the comparison starts from that one.
   */
  Optional<ObjectNode> compare(Owner owner,UUID practice,JsonNode opening,JsonNode model,Supplier<byte[]> file,RowCsvChoices choices) {
    var key=new CsvComparisons.Key(practice,model.required("revision").intValue());
    if(!comparisons.reserved(key)) {
      CsvIdentityPlan.Base base=null;
      String type="CSV_"+hash(model.at("/plan/roots/record")).substring(7,23).toUpperCase(Locale.ROOT),part=partition;
      if(replaces(opening)) {
        var published=base(owner,opening.get("destination"));
        var generation=generation(CsvComparisons.Key.of(published.start()));
        if(generation.isEmpty()) return Optional.empty();
        base=new CsvIdentityPlan.Base(published.model(),published.start(),published.outcome(),generation.get(),published.decisionId());
        type=base.start().required("typeCode").asText();
        part=base.start().required("partitionKey").asText();
      }
      comparisons.prepare(opening,model,file.get(),choices,base,JSON.createArrayNode(),practice,type,part,false);
    }
    return Optional.of(comparisons.status(key));
  }

  Optional<ObjectNode> status(UUID practice,int revision) {
    var key=new CsvComparisons.Key(practice,revision);
    return comparisons.reserved(key)?Optional.of(comparisons.status(key)):Optional.empty();
  }

  private Optional<String> generation(CsvComparisons.Key base) {
    var state=comparisons.status(base);
    if("APPLIED".equals(state.path("state").asText())) return Optional.of(state.at("/result/generationRef").asText());
    if(Set.of("READY","BOUND").contains(state.path("state").asText())) comparisons.lookup(base);
    return Optional.empty();
  }

  /** The published version learns its generation at once: the next file starts from there. Its failure is only a delay. */
  void promoted(UUID practice,int revision) {
    var key=new CsvComparisons.Key(practice,revision);
    if(comparisons.reserved(key)) comparisons.lookup(key,true);
  }

  /** The same after every later state of the comparison: what the person approved does not move. */
  Optional<Version> version(UUID practice,int revision) {
    var key=new CsvComparisons.Key(practice,revision);
    if(!comparisons.reserved(key)) return Optional.empty();
    var job=comparisons.job(key);
    var result=job.log.get("result");
    if(result==null || !result.has("comparisonHash")) return Optional.empty();
    var pin=CsvComparison.version(job.start,result);
    return Optional.of(new Version(pin,CsvComparison.asset(job.start,job.manifest,pin),job.start.required("typeCode").asText(),result));
  }

  /** The differences that a person can still approve. */
  Version ready(UUID practice,int revision) {
    var state=status(practice,revision).map(s->s.path("state").asText()).orElse("");
    if(!Set.of("READY","BOUND").contains(state)) throw new DomainFailure(
        org.springframework.http.HttpStatus.CONFLICT,"CSV_BASE_CHANGED",BASE_CHANGED);
    return version(practice,revision).orElseThrow();
  }

  /** A comparison that will not end. The text is for the person. Null while it goes on, or is ready. */
  static String ended(JsonNode state) {
    return switch(state.path("state").asText()) {
      case "STALE" -> BASE_CHANGED;
      case "EXPIRED" -> "Il confronto con i dati pubblicati è scaduto dopo sette giorni. Ricarica il file per rifarlo.";
      case "BLOCKED" -> "Il confronto con i dati pubblicati è stato respinto. Nulla è cambiato. "
          +"Chiedi all’amministratore di verificare i permessi sull’elenco, poi ricarica il file.";
      default -> null;
    };
  }

  /** Why the plan cannot follow the published one, for the person. */
  static String refused(RuntimeException failure) {
    if(failure instanceof DomainFailure d) {
      if("CSV_BASE_CHANGED".equals(d.code())) return BASE_CHANGED;
      if("CSV_RENAME".equals(d.code())) return "Conferma quale colonna ha cambiato nome.";
      if("CSV_KEY_CHANGE".equals(d.code())) return "Ripristina la chiave precedente oppure crea un nuovo elenco.";
    }
    return switch(String.valueOf(failure.getMessage())) {
      case "CSV_ALL_ROWS_QUARANTINED" -> "Nessuna riga può entrare: gli oggetti collegati senza chiave non si distinguono fra loro.";
      case RowCsvRows.REDUNDANT -> RowRefusal.message(RowCsvRows.REDUNDANT);
      case "CSV_KEY_CHANGE","CSV_ROLE" -> "Ripristina la chiave e i ruoli precedenti. Se hai un altro elenco, crealo come elenco distinto.";
      default -> null;
    };
  }
}
