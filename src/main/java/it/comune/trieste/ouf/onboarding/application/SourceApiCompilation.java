package it.comune.trieste.ouf.onboarding.application;

import java.util.*;

/**
 * Compilation of a {@code COLLECTION} unit into the published configuration (ouf.source-api.v1 §5) and the THS card.
 * The input is the immutable snapshot frozen by the review: profile, normalized extraction and source declarations.
 * The credential never enters the bundle; only the governed bindingRef does.
 */
public final class SourceApiCompilation {
  public static final String ACQUISITION_MODE = "VERTICAL_SOURCE_V1", ADAPTER_ID = "vertical-source-v1",
      ADAPTER_PROFILE_REF = "adapter://vertical-source/1";
  static final Map<String,String> INCREMENTAL = Map.of("CURSOR","CHANGE_TOKEN","WATERMARK","LAST_MODIFIED","SNAPSHOT","SNAPSHOT_DIFF");

  /** Installation parameters of the scheduled policy (D-065), validated by ConfigurationValidator. */
  public record Policy(String timeZone, int misfireToleranceSeconds, int sourceTimeoutSeconds, int maxRetryAttempts,
                       int maxRetryElapsedSeconds, int incidentDedupWindowSeconds, int operationalRetentionDays,
                       String operationalVisibilityClass, int retryBackoffSeconds) {
    public static Policy defaults(String timeZone) {
      return new Policy(timeZone, 60, 20, 100, 86_400, 3_600, 30, "TENANT_OPERATIONAL", 5);
    }
  }

  private SourceApiCompilation() {}

  /**
   * Returns a copy of {@code configuration} with bundle source, bindingRef, syncProfile and the API parts of the
   * extraction profile replaced from the snapshot. Mapping, identity and UDP parts stay as reviewed.
   */
  @SuppressWarnings("unchecked")
  public static Map<String,Object> compile(Map<String,Object> configuration, Map<String,Object> snapshot, Policy policy) {
    var extraction = (Map<String,Object>)snapshot.get("extraction");
    var unit = (Map<String,Object>)snapshot.get("unit_profile");
    var entry = (Map<String,Object>)((Map<String,Object>)snapshot.get("source_schema")).get("entry");
    if (!"READY".equals(snapshot.get("status"))) throw new IllegalArgumentException("ONB_UNIT_REJECTED");
    String sourceId = (String)snapshot.get("source_id"), mode = (String)extraction.get("mode");
    if (mode == null || !INCREMENTAL.containsKey(mode)) throw new IllegalArgumentException("ONB_API_EXTRACTION_INVALID");
    var out = deepCopy(configuration);

    var bundle = child(out, "bundle");
    var source = child(bundle, "source");
    source.put("sourceId", sourceId);
    source.put("sourceKind", "EXTERNAL_API");
    source.put("acquisitionMode", "PULL");
    bundle.put("bindingRef", snapshot.get("binding_ref"));

    var sync = new LinkedHashMap<String,Object>();
    sync.put("bootstrap", "FULL_SNAPSHOT");
    sync.put("incremental", INCREMENTAL.get(mode));
    sync.put("pageSize", extraction.get("pageSize"));
    sync.put("pollInterval", extraction.get("pollInterval"));
    var operational = new LinkedHashMap<String,Object>();
    operational.put("timeZone", policy.timeZone());
    operational.put("misfireToleranceSeconds", policy.misfireToleranceSeconds());
    operational.put("sourceTimeoutSeconds", policy.sourceTimeoutSeconds());
    operational.put("maxRetryAttempts", policy.maxRetryAttempts());
    operational.put("maxRetryElapsedSeconds", policy.maxRetryElapsedSeconds());
    operational.put("incidentDedupWindowSeconds", policy.incidentDedupWindowSeconds());
    operational.put("operationalRetentionDays", policy.operationalRetentionDays());
    operational.put("operationalVisibilityClass", policy.operationalVisibilityClass());
    sync.put("operationalPolicy", operational);
    sync.put("retryBackoffSeconds", policy.retryBackoffSeconds());
    out.put("syncProfile", sync);

    var profile = child(out, "extractionProfile");
    profile.put("sourceId", sourceId);
    var selection = new LinkedHashMap<String,Object>();
    selection.put("apiProfileId", snapshot.get("profile_id").toString());
    selection.put("unitProfileRef", Map.of("profileId", snapshot.get("profile_id").toString(), "profileVersion", snapshot.get("profile_version"),
        "unitRef", SourceApiSchema.UNIT_REF, "schemaHash", snapshot.get("schema_hash")));
    selection.put("bindingRef", snapshot.get("binding_ref"));
    selection.put("collection", snapshot.get("collection"));
    profile.put("selection", selection);
    var frozen = new LinkedHashMap<String,Object>();
    for (String key : SourceApiReadiness.EXTRACTION_KEYS) frozen.put(key, extraction.get(key));
    frozen.put("bootstrap", extraction.get("bootstrap"));
    frozen.put("deletions", extraction.get("deletions"));
    frozen.put("deltaModes", entry.get("deltaModes"));
    frozen.put("retention", entry.get("retention"));
    frozen.put("maxLateness", entry.get("maxLateness"));
    frozen.put("retainedFrom", entry.get("retainedFrom"));
    frozen.put("epoch", snapshot.get("epoch"));
    frozen.put("schemaVersion", snapshot.get("schema_version"));
    frozen.put("fieldsSha256", snapshot.get("fields_sha256"));
    profile.put("sync", frozen);
    var runtime = child(profile, "runtime");
    runtime.remove("credentialRef");
    runtime.put("unitKind", "COLLECTION");
    runtime.put("unitRef", SourceApiSchema.UNIT_REF);
    runtime.put("readParameters", unit.get("readParameters"));
    var execution = child(runtime, "execution");
    execution.put("acquisitionMode", ACQUISITION_MODE);
    execution.put("adapterId", ADAPTER_ID);
    execution.put("adapterProfileRef", ADAPTER_PROFILE_REF);
    execution.put("readParameters", unit.get("readParameters"));
    return out;
  }

  /** The Italian THS card (D-081, D-083): never the origin, every extraction parameter, bootstrap, deletions, recovery. */
  @SuppressWarnings("unchecked")
  public static List<Map<String,String>> reviewCard(Map<String,Object> snapshot) {
    var x = (Map<String,Object>)snapshot.get("extraction");
    var readiness = (Map<String,Object>)snapshot.get("readiness");
    var unit = (Map<String,Object>)snapshot.get("unit_profile");
    var rows = new ArrayList<Map<String,String>>();
    row(rows, "Collegamento", Objects.toString(ManagedReviewSnapshot.child(snapshot,"source_schema").get("bindingTitle"),""),
        "Riferimento governato al verticale. Indirizzo e credenziale restano nella configurazione d'installazione e qui non compaiono.");
    row(rows, "Collezione", unit.get("unitName") + " (" + snapshot.get("collection") + ")", "Ogni collezione diventa una sorgente distinta.");
    row(rows, "Schema approvato", "versione " + snapshot.get("schema_version") + ", " + unit.get("columnCount") + " campi, SHA-256 " + snapshot.get("fields_sha256"),
        "L'acquisizione confronta questa versione e l'impronta dei campi a ogni lettura.");
    row(rows, "Modalità", String.valueOf(x.get("mode")), switch (String.valueOf(x.get("mode"))) {
      case "CURSOR" -> "Legge gli eventi nell'ordine di arrivo, ripartendo dall'ultima posizione confermata.";
      case "WATERMARK" -> "Legge le modifiche successive all'ultimo istante confermato, con un margine di sicurezza.";
      default -> "Rilegge ogni volta lo stato completo e confronta le assenze.";
    });
    row(rows, "Pagina", x.get("pageSize") + " elementi", "Numero massimo di elementi letti per richiesta.");
    row(rows, "Frequenza", String.valueOf(x.get("pollInterval")), "Intervallo fra due letture.");
    row(rows, "Margine di rilettura", Objects.toString(x.get("lookback"), "non usato"), "Solo per WATERMARK: copre i ritardi dichiarati dalla fonte.");
    row(rows, "Margine d'orologio", String.valueOf(x.get("clockMargin")), "Tolleranza fra l'orologio della fonte e quello di ouf.");
    row(rows, "Ordine delle revisioni", String.valueOf(x.get("revisionFrom")), "Campo che stabilisce quale versione di un oggetto è più recente.");
    row(rows, "Pagine in volo", String.valueOf(x.get("maxInFlightPages")), "Pagine consegnate e non ancora confermate, al massimo.");
    row(rows, "Protezione dalle cancellazioni di massa", x.get("massDeletionGuard") + "%",
        "Oltre questa quota di assenze in uno snapshot l'acquisizione si ferma e chiede una conferma.");
    row(rows, "Riconciliazione periodica", Objects.toString(x.get("reconcileEvery"), "nessuna"), "Snapshot di controllo per le cancellazioni perse.");
    row(rows, "Primo caricamento", "SNAPSHOT".equals(x.get("bootstrap")) ? "da uno snapshot completo" : "dall'inizio della storia della fonte",
        "Stabilisce il punto da cui valgono le garanzie di completezza.");
    row(rows, "Cancellazioni", "EXPLICIT".equals(x.get("deletions")) ? "eventi espliciti della fonte" : "assenza dagli snapshot",
        "Come ouf riconosce che un oggetto non esiste più.");
    row(rows, "Finestra di recupero", String.valueOf(readiness.get("recoveryWindow")),
        "Durata massima di un blocco senza perdere eventi: oltre, serve una ripresa completa con conferma.");
    row(rows, "Cambio di schema", "consumo fermo e avviso",
        "Se la fonte cambia schema, il consumo si ferma, compare l'avviso e, dopo la revisione, si riprende dalla posizione ferma.");
    return rows;
  }

  private static void row(List<Map<String,String>> rows, String label, String value, String explanation) {
    var out = new LinkedHashMap<String,String>();
    out.put("label", label); out.put("value", value); out.put("explanation", explanation);
    rows.add(out);
  }

  @SuppressWarnings("unchecked")
  private static Map<String,Object> child(Map<String,Object> parent, String key) {
    if (!(parent.get(key) instanceof Map<?,?>)) parent.put(key, new LinkedHashMap<String,Object>());
    return (Map<String,Object>)parent.get(key);
  }

  @SuppressWarnings("unchecked")
  private static Map<String,Object> deepCopy(Map<String,Object> value) {
    var out = new LinkedHashMap<String,Object>();
    value.forEach((k, v) -> out.put(k, copy(v)));
    return out;
  }

  @SuppressWarnings("unchecked")
  private static Object copy(Object value) {
    if (value instanceof Map<?,?> map) return deepCopy((Map<String,Object>)map);
    if (value instanceof List<?> list) return new ArrayList<>(list.stream().map(SourceApiCompilation::copy).toList());
    return value;
  }
}
