package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.authorization.MappingReader;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowPeriodicGrant.*;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
final class RowCsvExecution {
  static String publicState(String phase) {
    return switch(phase) {
      case "DRAFT" -> "PINNED";
      case "PASS" -> "VERIFIED";
      case "PREFLIGHT" -> "CANDIDATE_FROZEN";
      case "CHECKING" -> "RESERVED";
      case "INSTALLING" -> "PUBLISHED";
      case "EXECUTING" -> "AUTHORIZED";
      case "PROMOTING" -> "OUTCOME_READY";
      default -> phase;
    };
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record LoadOutcome(boolean hasExcluded,boolean hasAnomalies,boolean hasUnreadable,Boolean hasPending,
                     boolean hasBlocks,Set<Integer> anomalyOrdinals,Set<Integer> unreadableOrdinals,Set<Integer> pendingOrdinals) {}

  static void describe(Map<String,Object> out,String state,JsonNode scope,JsonNode outcome) {
    describe(out,state,scope,outcome,null);
  }

  static void describe(Map<String,Object> out,String state,JsonNode scope,JsonNode outcome,JsonNode model) {
    var msg=switch(state) {
      case "APPROVED" -> "Hai approvato questa revisione. Sto preparando il caricamento.";
      case "PREFLIGHT","CHECKING" -> "Sto verificando che i servizi possano caricare il file.";
      case "PUBLISHED","INSTALLING" -> "Configurazione pubblicata. Attendo la conferma di installazione.";
      case "INSTALLED" -> "Installazione confermata. Attendo l’avvio del caricamento.";
      case "EXECUTING" -> "Caricamento autorizzato. Attendo la ricevuta delle righe elaborate.";
      case "PROMOTING" -> "Elaborazione conclusa. Sto verificando la disponibilità dei dati.";
      case "VISIBLE" -> "I dati sono consultabili.";
      case "HELD" -> "Un servizio è temporaneamente indisponibile. Il controllo riprenderà automaticamente.";
      case "BLOCKED" -> "Caricamento sospeso. Chiedi al responsabile della fonte di verificare il blocco.";
      default -> throw new IllegalArgumentException("CSV_STATE");
    };
    require(!"VISIBLE".equals(state) || scope!=null && outcome!=null && "COMPLETE".equals(outcome.path("status").asText()),"CSV_VISIBLE");
    state=publicState(state);
    out.put("state",state);
    if(scope!=null) {
      out.put("publicationRef",text(scope,"bundleRef"));
      out.put("canonicalType",text(scope,"typeCode"));
    }
    if(outcome!=null) {
      long excluded=0,anomalies=0,unreadable=0;
      var columns=new java.util.TreeMap<String,Long>();
      var ordinals=model==null?Map.<String,Integer>of():RowCsvRowOutcome.ordinals(model.at("/source/projection/header"));
      var leaves=model==null?Map.<String,JsonNode>of():RowModel.index(model.at("/plan/leaves"),"field");
      var affected=new TreeSet<Integer>();
      var formats=new TreeSet<Integer>();
      var pendingFields=new TreeSet<Integer>();
      for(var entry:outcome.required("excluded")) excluded=Math.addExact(excluded,counter(entry,"count",0));
      for(var entry:outcome.required("anomalies")) {
        long count=counter(entry,"count",0);
        anomalies=Math.addExact(anomalies,count);
        Integer index=ordinals.get(entry.path("field").asText());
        if (count>0 && index!=null) {
          affected.add(index);
          switch (entry.path("code").asText()) {
            case "DOUBT" -> pendingFields.add(index);
            case "UNRESOLVED_CODE" -> {
              // LotOutcome counts only verified vocabularies in pendingSummary.
              var leaf=leaves.get(entry.get("field").asText());
              if (leaf!=null && CodelistPractice.verified(leaf)) pendingFields.add(index);
            }
            case "FORMAT" -> formats.add(index);
          }
        }
        if ("FORMAT".equals(entry.path("code").asText())) {
          unreadable=Math.addExact(unreadable,count);
          columns.merge(text(entry,"field"),count,Math::addExact);
        }
      }
      long represented=counter(outcome,"represented",0);
      int blocks=outcome.required("blocks").size();
      out.put("represented",represented);
      out.put("excluded",excluded);
      out.put("anomalies",anomalies);
      out.put("unreadable",unreadable);
      // Names of the columns and counts, never values.
      if (unreadable>0) out.put("unreadableColumns",columns.entrySet().stream().filter(e->e.getValue()>0)
          .map(e->Map.of("name",e.getKey(),"count",e.getValue())).toList());
      if (outcome.has("pendingSummary")) {
        var pending=outcome.required("pendingSummary");
        out.put("pendingSummary",Map.of("codes",counter(pending,"codes",0),
            "occurrences",counter(pending,"occurrences",0)));
      }
      out.put("blocks",blocks);
      Boolean pending=outcome.has("pendingSummary")?outcome.at("/pendingSummary/occurrences").asLong()>0:null;
      out.put("loadOutcome",new LoadOutcome(excluded>0,anomalies>0,unreadable>0,pending,blocks>0,
          affected,formats,Boolean.TRUE.equals(pending)?pendingFields:Set.of()));
      msg+=" Righe rappresentate "+represented+", escluse "+excluded+", anomalie "+anomalies+", blocchi "+blocks
          +(unreadable>0?", celle illeggibili lasciate vuote: "+unreadable:"")+".";
    }
    out.put("message",msg);
    if ("BLOCKED".equals(state)) out.put("next",SourceApiNext.blocked("CSV_BLOCKED","OPERATOR",List.of(),msg));
    else if ("VISIBLE".equals(state)) out.put("next",SourceApiConversation.done("CSV_VISIBLE",msg,"SUCCEEDED"));
    else {
      var next=SourceApiNext.step("POLL","CSV_"+state,msg);
      next.put("tool","source.onboarding.read");
      next.put("arguments",Map.of("sourceId",Objects.toString(out.get("sourceId"),""),
          "onboardingVersionId",Objects.toString(out.get("onboardingVersionId"),"")));
      next.put("terminalStates",List.of("VISIBLE","BLOCKED","HELD"));
      next.put("pollAfterSeconds",15);
      out.put("next",next);
    }
  }

  private static final Map<String,String> OUTCOME_ERRORS=Map.of(
      "OUTCOME_SCHEMA","La ricevuta del lotto non rispetta il formato previsto.",
      "OUTCOME_HASH","L’impronta della ricevuta del lotto non corrisponde al contenuto.",
      "OUTCOME_COVERAGE","Le misure di copertura del lotto non sono coerenti.",
      "OUTCOME_PENDING_SUMMARY","Il riepilogo dei codici irrisolti del lotto non è coerente.",
      "OUTCOME_ROWS","Il conteggio delle righe del lotto non è coerente.",
      "OUTCOME_INVALID","La ricevuta del lotto non corrisponde alle regole approvate.");

  static final Map<String,String> LIMITS=Map.of(
      "ING_CODELIST_MEMORY_LIMIT","Gli elenchi ufficiali usati dal file sono troppo grandi per la memoria disponibile. "
          +"Non è stato pubblicato nulla da questo file. Usa meno elenchi ufficiali o rivolgiti a chi amministra ouf.",
      "ING_FILE_TOO_LARGE","Il file supera il limite di dimensione consentito. Non è stato pubblicato nulla da questo file. "
          +"Dividi il file in file più piccoli o rivolgiti a chi amministra ouf.");

  static void warnLimit(String phase,String code) {
    LOG.warn("CSV_RUN_HELD phase={} reason={} message={}",phase,code,LIMITS.get(code));
  }

  static String stopped(String reason,boolean published) {
    if(LIMITS.containsKey(reason)) return LIMITS.get(reason);
    if(OUTCOME_ERRORS.containsKey(reason)) return OUTCOME_ERRORS.get(reason);
    return switch(reason) {
      case "REVOKED" -> "Caricamento fermato: l’autorizzazione è stata revocata o la fonte è stata disattivata. "
          +"Per caricare questi dati serve una nuova approvazione.";
      case "CONSENT_EXPIRED" -> "Il consenso della persona è scaduto.";
      case "VETO_CONFIRMED","CSV_INCOMPATIBLE" -> "Il destinatario ha rifiutato il caricamento. Verifica la proposta e ricarica il file.";
      case "CONTENT_CHANGED" -> "Il contenuto è diverso da quello approvato.";
      case TOO_LARGE -> tooLarge(0);
      case "VOCABULARY" -> "Caricamento fermato: dopo la tua approvazione il vocabolario condiviso è cambiato. "
          +"Il file e le tue scelte non sono stati modificati. Ricarica il file per approvare un piano con il vocabolario aggiornato.";
      case BASE_CHANGED -> "L’elenco è cambiato nel frattempo. Ricarica il file, rifai il confronto e approva le differenze.";
      case "SUPERSEDED" -> "Questa pratica è stata sostituita: hai approvato di nuovo lo stesso file in una pratica più recente. "
          +(published?"":"Da qui non sarà pubblicato nulla. ")+"Segui la pratica più recente.";
      case "DUPLICATE" -> "I dati di questo file sono già pubblicati da una tua pratica precedente, che resta valida. "
          +"Da qui non sarà pubblicato nulla. Se i dati pubblicati vanno bene, segui la pratica precedente. Se volevi correggere "
          +"il modello, la pubblicazione precedente va prima ritirata. Poi ricarica il file.";
      case "DUPLICATE_LINKED" -> "I dati di questo file sono già pubblicati da una tua pratica precedente. "
          +"Per cambiare che cosa è pubblico, apri quella pubblicazione. Non serve ricaricare il file. Se invece il significato "
          +"era sbagliato, dalla stessa pagina puoi ritirarla e poi ricaricare il file.";
      default -> "Caricamento fermato: il contenuto non corrisponde a quello approvato o è stato respinto. "
          +"Ricarica il file per aprire una nuova pratica.";
    };
  }

  static final String TOO_LARGE="TOO_LARGE", BASE_CHANGED="BASE_CHANGED";

  /** Asking again would not help: the text says what does. */
  static String tooLarge(long rows) {
    return "Caricamento fermato: il file è troppo grande per uno dei servizi collegati"
        +(rows>0?String.format(Locale.ITALY,". Ha %,d %s",rows,rows==1?"riga":"righe"):"")
        +". Non sarà riprovato e nessun dato è stato caricato. Dividilo in file più piccoli e caricali uno alla volta. "
        +"L’amministratore può controllare il massimo di righe configurato nei servizi.";
  }

  private static final java.time.format.DateTimeFormatter CLOCK=java.time.format.DateTimeFormatter
      .ofPattern("dd/MM 'alle' HH:mm").withZone(ZoneId.of("Europe/Rome"));

  @Value("${ouf.onboarding.row-model.csv-admin-after-seconds:600}")
  private long adminAfterSeconds=600;

  private String waiting(Map<String,Object> row,boolean scheduled) {
    String cause=scheduled && row.get("waiting_reason") instanceof String reason?reason:"ACCESS";
    return waiting(cause,scheduled && row.get("waiting_since") instanceof java.sql.Timestamp since?since.toInstant():null,
        row.get("next_at") instanceof java.sql.Timestamp next?next.toInstant():null,Clock.systemUTC(),adminAfterSeconds);
  }

  static String waiting(String cause,Instant since,Instant next) {
    return waiting(cause,since,next,Clock.systemUTC(),600);
  }

  static String waiting(String cause,Instant since,Instant next,Clock clock,long threshold) {
    var text=new StringBuilder("Un servizio è temporaneamente indisponibile. Il controllo riprenderà automaticamente.");
    text.append(switch(cause) {
      case "DATABASE" -> " La base dati non risponde.";
      case "ACCESS" -> " Il permesso per questo passaggio non è attivo.";
      case "PENDING" -> " Manca ancora una conferma.";
      case "CONFIGURATION" -> " Il collegamento tra i servizi non funziona correttamente.";
      default -> " Un servizio collegato non è pronto.";
    });
    if(RowRetry.administrative(cause) && since!=null && Duration.between(since,clock.instant()).getSeconds()>=threshold)
      text.append(" Serve l’intervento dell’amministratore. Non devi fare nulla.");
    if(since!=null && next!=null && next.isAfter(clock.instant()))
      text.append(" In attesa dal ").append(CLOCK.format(since)).append(", prossimo tentativo il ")
          .append(CLOCK.format(next)).append('.');
    return text.toString();
  }

  /** The optional header X-OUF-Lot-State. Anything unexpected is ignored. */
  static ObjectNode notice(String header) {
    if(header==null || header.length()>1024) return null;
    try {
      var told=parse(header.getBytes(StandardCharsets.UTF_8));
      String state=text(told,"state");
      var out=JSON.createObjectNode().put("state",state);
      if("RUNNING".equals(state)) return out;
      if(!Set.of("WAITING","CLOSED").contains(state)) return null;
      out.put("reason",text(told,"reason")).put("since",instant(told,"since").toString());
      if("WAITING".equals(state)) out.put("nextAttemptAt",instant(told,"nextAttemptAt").toString());
      return out;
    } catch(RuntimeException unusable) { return null; }
  }

  /** The lot has ended in Ingestion without an outcome: nothing more will arrive. Null while it can still go on. */
  private static String ended(ObjectNode notice) {
    if(notice==null || !"CLOSED".equals(text(notice,"state"))) return null;
    String renew=" Per caricare questi dati serve una nuova approvazione: ricarica il file per aprire una nuova pratica.";
    return "Il caricamento delle righe si è fermato e non riprenderà da solo. Da questa pratica non è stato pubblicato nulla."
        +switch(text(notice,"reason")) {
          case "REVOKED" -> " L’autorizzazione non era più valida."+renew;
          case "EXPIRED" -> " Il consenso era scaduto."+renew;
          case "DISCARDED" -> " Il lotto è stato scartato."+renew;
          case "CSV_BASE_CHANGED" -> " L’elenco è cambiato nel frattempo. Ricarica il file, rifai il confronto e approva le differenze.";
          case RowControlGateway.INSTALL_HELD -> " Un controllo di ouf lo ha fermato e il problema può non dipendere dal file. Ricarica il file. "
              +"Se succede di nuovo, avvisa l’amministratore e comunica il codice "+RowControlGateway.INSTALL_HELD+".";
          // Ingestion says INVALID also for a refusal between services, which nobody can correct in the file.
          default -> " Il motivo può non dipendere dal file: caricarlo di nuovo potrebbe non bastare. "
              +"Chiedi a un amministratore di verificare perché Ingestion ha chiuso il lotto.";
        };
  }

  private String lot(ObjectNode notice) {
    if(notice==null || !"WAITING".equals(text(notice,"state"))) return null;
    return waiting(switch(text(notice,"reason")) {
      case "TOKEN","ACCESS" -> "ACCESS";
      case "DATABASE" -> "DATABASE";
      case "PENDING" -> "PENDING";
      case "CONFIGURATION","TLS","CSV_APPROVAL_MISMATCH" -> "CONFIGURATION";
      default -> "SERVICE";
    },instant(notice,"since"),instant(notice,"nextAttemptAt"),Clock.systemUTC(),adminAfterSeconds);
  }

  // Until publication a new day can be opened without any effect outside: nothing has been installed.
  private static final Set<String> RENEWABLE=Set.of("APPROVED","PREFLIGHT","CHECKING");

  /** The only reasons that close a run. They are recorded facts, never the outcome of a failed call. */
  static final String CLOSURE="""
        select case
          when v.state='REVOKED'
            or s.status='DISABLED' or x.phase<>'VISIBLE' and (v.state not in ('DRAFT','ACTIVE') or c.status<>'CONFIRMED'
              or ouf_onboarding.row_withdrawal_head(p.tenant_id,p.source_id)<>0)
            or exists(select from ouf_onboarding.row_mapping_bundle b join ouf_onboarding.row_mapping_withdrawal_outbox w
              on w.scope=b.bundle_ref where b.publication_id=x.publication_id)
            or exists(select from ouf_authorization.row_iam_revocation where tenant_id=p.tenant_id and source_id=p.source_id and closes)
            or exists(select from ouf_onboarding.row_control_event where tenant_id=p.tenant_id and source_id=p.source_id and not allowed)
            then 'REVOKED'
          when exists(select from ouf_onboarding.row_lot_outcome o join ouf_onboarding.row_lot_conflict k using(lot_key)
            where o.receipt_id=x.receipt_id) then 'CONFLICT'
          when x.incident='VETO' and x.publication_id in
            (select publication_id from ouf_onboarding.row_mapping_bundle) then 'VETO_CONFIRMED'
          when x.incident is not null and x.incident not in (:passing) then x.incident
          when x.phase not in ('VISIBLE','BLOCKED') and exists(select from ouf_onboarding.approval_decision d
            where d.challenge_id=x.challenge_id and d.consent_until<=clock_timestamp()) then 'CONSENT_EXPIRED'
          end
        from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
        join ouf_onboarding.source s on s.source_id=p.source_id
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id
        join ouf_onboarding.approval_challenge c on c.challenge_id=x.challenge_id
        where x.practice_id=%s
      """;

  private String closure(UUID practice) {
    return db.sql(CLOSURE.formatted(":p")).param("p",practice).param("passing",PASSING).query((r,i)->Optional.ofNullable(r.getString(1)))
        .optional().orElseThrow(SecurityException::new).orElse(null);
  }

  // Written by the previous version for any failure. None of them proves a refusal.
  static final Set<String> PASSING=Set.of("BUDGET","INTERVENTION","VETO");

  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final RowControlGateway transport;
  private final org.springframework.beans.factory.ObjectProvider<RowPublication> publication;
  private final PublishedBundleCompiler compiler;
  private final RuntimePublicationEnvelope envelopes;
  private final AuthorizationPolicyRegistry registry;
  private final RowSemantic semantic;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private OpenDataDelivery internet;
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RowCsvExecution.class);
  private final org.springframework.beans.factory.ObjectProvider<ManagedFileStagingStore> storage;
  @org.springframework.beans.factory.annotation.Autowired private RowCsvReadings readings=RowCsvReadings.none();
  @Value("${ouf.onboarding.row-model.codelist-v1-enabled:false}") private boolean codesEnabled;
  @Value("${ouf.onboarding.row-model.ingestion-client:}") private String reader;
  @Value("${ouf.onboarding.row-model.udp-client:}") private String udp;
  @org.springframework.beans.factory.annotation.Autowired @org.springframework.context.annotation.Lazy
  private RowCsvPractice practice;
  @Value("${ouf.onboarding.row-model.workload-tenant:}") private String tenant;
  @Value("${ouf.onboarding.published-data.enabled:false}") private boolean publishedData;
  @Value("${ouf.onboarding.row-model.visibility-enabled:false}") private boolean visibilityEnabled;

  RowCsvExecution(JdbcClient db,TransactionTemplate tx,Optional<RowControlGateway> channel,
                  org.springframework.beans.factory.ObjectProvider<RowPublication> publication,
                  PublishedBundleCompiler compiler,RuntimePublicationEnvelope envelopes,AuthorizationPolicyRegistry registry,
                  RowSemantic semantic,org.springframework.beans.factory.ObjectProvider<ManagedFileStagingStore> storage) {
    this.db=db;
    this.tx=tx;
    this.transport=channel.orElse(null);
    this.publication=publication;
    this.compiler=compiler;
    this.envelopes=envelopes;
    this.registry=registry;
    this.semantic=semantic;
    this.storage=storage;
  }

  private static ObjectNode doc(Map<String,Object> row,String key) {
    var value=(String)row.get(key);
    return value==null?null:parse(value.getBytes(StandardCharsets.UTF_8));
  }

  // All but the candidate, which grows with the file.
  private static final String STATE="""
      x.practice_id,x.publication_id,x.phase,x.started_at,x.next_at,x.incident,x.facts,x.proofs,x.pair,x.technical,x.request_body,
      x.receipt_id,x.visible_head,x.routes_binding,x.waiting_since,x.waiting_reason,x.lot_notice,x.proof_generation,x.reissue
      """;

  /** The withdrawn authorization, told in the same way before and after the approval. */
  static Map<String,Object> revoked() {
    return SourceApiNext.blocked("CSV_REVOKED","OPERATOR",List.of(),stopped("REVOKED",false)+NOTICE);
  }

  /**
   * Empty when the practice is not a withdrawn publication. False while a receipt is missing, or has to be asked again
   * after a recovery. An authorization revoked before the withdrawal is another matter: nobody asked to withdraw then.
   */
  Optional<Boolean> withdrawal(UUID practice) {
    return db.sql("select "+VisibilityStore.RECEIVED+"""
        from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
        join ouf_onboarding.source s on s.source_id=p.source_id and s.status='DISABLED'
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.state='ACTIVE'
        join ouf_onboarding.row_mapping_bundle b on b.publication_id=x.publication_id
        join ouf_onboarding.row_mapping_withdrawal_outbox w on w.scope=b.bundle_ref
        left join ouf_onboarding.csv_withdrawal_check k on k.event_id=w.event_id
        where x.practice_id=:p and x.phase='VISIBLE' and (k.actor is not null
          or not exists(select from ouf_authorization.row_iam_revocation where tenant_id=p.tenant_id and source_id=p.source_id and closes))
        """).param("p",practice).param("epoch",java.sql.Timestamp.from(Instant.parse(permitsNotBefore)))
        .query(Boolean.class).optional();
  }

  /** The chat knows only that it happened: who and why are on the page. */
  static CsvPracticeState withdrawn(boolean done,Map<String,Object> out) {
    String message=done?"La pubblicazione di questo file è stata ritirata. I dati non sono più consultabili e questa pubblicazione "
            +"non si può ripristinare. Per pubblicarli di nuovo, ricarica il file."
        :"Ritiro in corso. Sto riprovando da solo. I dati non sono già più mostrati nella pagina.";
    Map<String,Object> next;
    if(done) next=SourceApiNext.blocked("CSV_WITHDRAWN","HUMAN_THS",List.of(),message);
    else {
      next=SourceApiNext.step("POLL","CSV_SERVICE_WAIT",message);
      next.put("tool","source.onboarding.read");
      next.put("arguments",Map.of("sourceId",out.get("sourceId").toString(),"onboardingVersionId",out.get("onboardingVersionId").toString()));
      next.put("terminalStates",List.of("BLOCKED"));
      next.put("pollAfterSeconds",15);
      next.put("deadline",Instant.now().plusSeconds(900).toString());
    }
    out.put("state","HELD");
    out.put("message",message);
    out.put("next",next);
    return done?CsvPracticeState.WITHDRAWN:CsvPracticeState.WAITING;
  }

  private static final String NOTICE=" Avviso per l’amministratore. Verifica il motivo del rifiuto.";

  CsvPracticeState progress(UUID practice,Map<String,Object> out) {
    return progress(practice,out,null);
  }

  CsvPracticeState progress(UUID practice,Map<String,Object> out,JsonNode model) {
    var rows=db.sql("""
        select %s,o.artifact,b.bundle_ref,p.base_practice
        from ouf_onboarding.csv_execution x
        join ouf_onboarding.csv_practice p using(practice_id)
        left join ouf_onboarding.row_mapping_bundle b on b.publication_id=x.publication_id
        left join ouf_onboarding.row_lot_outcome o on o.receipt_id=x.receipt_id
        where x.practice_id=:p
        """.formatted(STATE)).param("p",practice).query().listOfRows();
    if(rows.isEmpty()) { describe(out,"BLOCKED",null,null); return CsvPracticeState.STOPPED; }
    var row=rows.getFirst();
    String state=(String)row.get("phase");
    String closed=closure(practice);
    if(closed!=null) state="BLOCKED";
    boolean administrative=RowRetry.administrative(row.get("waiting_reason"));
    boolean scheduled=row.get("next_at") instanceof java.sql.Timestamp at && at.toInstant().isAfter(Instant.now());
    boolean suspended=false;
    if(!"VISIBLE".equals(state) && !"BLOCKED".equals(state)) {
      try {
        String source=(String)out.get("sourceId");
        if(transport==null) throw new SecurityException();
        transport.requirePreparation(tenant,source);
        suspended=!transport.csvProfile(tenant,source).accepts(row.get("routes_binding"));
      } catch(SecurityException | IllegalArgumentException denied) { suspended=true; }
      catch(DomainFailure waiting) {
        // The routes are not readable yet. The run says by itself that it is waiting.
        if(!waiting.code().startsWith("ONB_CONFIGURATION_")) throw waiting;
      }
    }
    var outcome=doc(row,"artifact");
    var facts=doc(row,"facts");
    var scope=row.get("bundle_ref")==null?null:facts.required("scope");
    if(scope!=null) require(row.get("bundle_ref").equals(text(scope,"bundleRef")),"CSV_REF");
    if("VISIBLE".equals(state)) require(RowCsvGrant.promoted(outcome,doc(row,"visible_head")),"CSV_VISIBLE");
    describe(out,state,scope,outcome,model);
    if("VISIBLE".equals(state) && db.sql("select state='SUPERSEDED' from ouf_onboarding.onboarding_version where onboarding_version_id=:p")
        .param("p",practice).query(Boolean.class).single()) {
      String message="Questa versione dell’elenco è stata sostituita da una più recente. I dati di oggi sono in quella.";
      out.put("message",message);
      out.put("next",SourceApiConversation.done("CSV_VERSION_REPLACED",message,"SUCCEEDED"));
      return CsvPracticeState.REPLACED;
    }
    if(closed!=null) {
      boolean installation=installIncident(closed)!=null;
      String message=installation?installationMessage((UUID)row.get("base_practice"))
          :stopped(practice,closed,!RENEWABLE.contains((String)row.get("phase")));
      if(installation) {
        out.put("state","HELD");
      } else if(OUTCOME_ERRORS.containsKey(closed)) {
        out.put("state","HELD");
        message+=" Chiedi all’amministratore di verificare la ricevuta di Ingestion.";
      } else if(Set.of("SUPERSEDED","CONSENT_EXPIRED","REVOKED","CONTENT_CHANGED","VETO_CONFIRMED","CSV_INCOMPATIBLE","INVALID","CONFLICT").contains(closed)
          || TOO_LARGE.equals(closed)) {
        out.put("state","HELD");
        message+=NOTICE;
      }
      out.put("message",message);
      out.put("next",SourceApiNext.blocked(!installation && "HELD".equals(out.get("state"))?"CSV_"+closed
          :"DUPLICATE".equals(closed) && !alreadyPublished(practice)?"CSV_DUPLICATE_WITHDRAWN":"CSV_BLOCKED","OPERATOR",List.of(),message));
    }
    // Only told, so the run stays open: a later notice, a receipt or a recorded closure still replaces this answer.
    var notice=doc(row,"lot_notice");
    if ("PROMOTING".equals(state) && notice!=null && !notice.path("receiptId").asText().equals(String.valueOf(row.get("receipt_id"))))
      notice=null;
    String ended=Set.of("PUBLISHED","INSTALLING","INSTALLED","EXECUTING","PROMOTING").contains(state)?ended(notice):null;
    if(ended!=null && "PROMOTING".equals(state))
      ended="La ricevuta è arrivata, ma Ingestion segnala che la consegna si è fermata. "
          +"Chiedi all’amministratore di verificare la disponibilità dei dati.";
    if(ended!=null) {
      out.put("state","HELD");
      out.put("message",ended);
      out.put("next",SourceApiNext.blocked("CSV_LOT_STOPPED","OPERATOR",List.of(),ended));
    }
    if("VISIBLE".equals(state) && !udp.isBlank() && hidden(scope,(String)out.get("sourceId")))
      out.put("message",out.get("message")+" In questo momento i dati non sono leggibili: il permesso di lettura non è attivo "
          +"oppure non è stato ancora ricontrollato. Torneranno leggibili da soli, senza un nuovo caricamento.");
    if(row.get("receipt_id")!=null) out.put("outcomeReceiptRef",row.get("receipt_id"));
    boolean waiting=false;
    if(out.get("next") instanceof Map<?,?> next && "POLL".equals(next.get("action"))) {
      var poll=new LinkedHashMap<String,Object>();
      next.forEach((k,v)->poll.put(k.toString(),v));
      var deadline=((java.sql.Timestamp)row.get("started_at")).toInstant().plusSeconds(86400);
      if(facts!=null && instant(facts,"expiresAt").isBefore(deadline)) deadline=instant(facts,"expiresAt");
      var pair=doc(row,"pair");
      if(pair!=null && validity(row).isBefore(deadline))
        deadline=validity(row);
      // The reading of the result, or the opening of a new day, is still ahead.
      if(!deadline.isAfter(Instant.now())) deadline=Instant.now().plusSeconds(900);
      // While rows are processed a long internal wait is normal, and UDP can end it early.
      boolean processing="EXECUTING".equals(state) || "PROMOTING".equals(state);
      if(row.get("reissue")!=null) {
        String message="Sto verificando di nuovo le autorizzazioni per lo stesso lotto.";
        if(scheduled || administrative) message+=" "+waiting(row,true);
        out.put("message",message);
        poll.put("userMessage",message);
      } else if(suspended || scheduled && !processing
          || administrative) {
        waiting=true;
        String message=waiting(row,scheduled || administrative);
        out.put("message",message);
        poll.put("userMessage",message);
      } else if(processing && lot(notice) instanceof String message) {
        out.put("message",message);
        poll.put("userMessage",message);
      }
      if(scheduled) {
        long seconds=Duration.between(Instant.now(),((java.sql.Timestamp)row.get("next_at")).toInstant()).toSeconds();
        poll.put("pollAfterSeconds",Math.max(5,Math.min(seconds,processing || administrative?60:900)));
      }
      poll.put("deadline",deadline.toString());
      out.put("next",poll);
    }
    return ended!=null?CsvPracticeState.STOPPED:CsvPracticeState.of((String)row.get("phase"),closed,waiting);
  }

  // The last decision received by UDP is no longer valid.
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.permits-not-before:1970-01-01T00:00:00Z}")
  private String permitsNotBefore="1970-01-01T00:00:00Z";

  private boolean hidden(JsonNode scope,String source) {
    return db.sql("""
        select not coalesce((select e.effective_at>=:cutoff and e.fresh_until>clock_timestamp() from ouf_onboarding.row_control_event e
          join ouf_onboarding.row_control_delivery d on d.event_id=e.event_id and d.recipient='UDP' and d.state='ACK'
          where e.tenant_id=:t and e.source_id=:s and e.stream=ouf_onboarding.row_read_stream(:r,'UDP')
          order by e.sequence desc limit 1),false)
        """).param("cutoff",java.sql.Timestamp.from(java.time.Instant.parse(permitsNotBefore)))
        .param("t",tenant).param("s",source).param("r",text(scope,"bundleRef")).query(Boolean.class).single();
  }

  private record Work(UUID id,UUID publication,UUID fence,String source,String phase,int attempt,Map<String,Object> row) {}

  private final java.util.concurrent.atomic.AtomicBoolean working=new java.util.concurrent.atomic.AtomicBoolean();
  private long maintained=System.nanoTime()-MAINTENANCE_NANOS;
  private static final long MAINTENANCE_NANOS=Duration.ofSeconds(2).toNanos();

  /** A step that succeeds leaves the next one ready, so go on until nothing is due. Another round looks after new work. */
  @org.springframework.scheduling.annotation.Scheduled(fixedDelay=1000,
      initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void poll() {
    if(transport==null || tenant.isBlank() || !working.compareAndSet(false,true)) return;
    Thread.startVirtualThread(()->{
      try {
        if(System.nanoTime()-maintained>=MAINTENANCE_NANOS) {
          maintain();
          maintained=System.nanoTime();
        }
        for(int n=0;n<50 && step();n++);
      } catch(RuntimeException unavailable) {
        LOG.warn("CSV_RUN_UNAVAILABLE cause={}",unavailable.getClass().getSimpleName());
      } finally { working.set(false); }
    });
  }

  void resume() {
    if(transport==null || tenant.isBlank()) return;
    maintain();
    step();
  }

  /** A wait chosen here, and the moment before which the service asked not to be called again. Database time. */
  private record Wait(Instant until,Instant from) {}

  // Only in this process. After a restart, or on another replica, a wait is simply not shortened.
  private final Map<UUID,Wait> waits=Collections.synchronizedMap(new LinkedHashMap<>() {
    @Override protected boolean removeEldestEntry(Map.Entry<UUID,Wait> eldest) { return size()>1024; }
  });
  private final java.util.concurrent.Semaphore askers=new java.util.concurrent.Semaphore(8);
  private static final Duration PATIENCE=Duration.ofSeconds(2);

  /**
   * Ingestion asks for its permission because it has received the publication, so UDP is installing it, or has just
   * done it: look now, once for each wait and never before UDP wants, and give the answer to this request if it comes
   * at once. The failures stay counted. No transaction is open and at most eight requests wait, each for two seconds.
   */
  private void awaitInstallation(UUID practice) {
    if(!askers.tryAcquire()) return;
    try {
      var wait=waits.remove(practice);
      if(wait!=null) db.sql("""
          update ouf_onboarding.csv_execution set next_at=greatest(clock_timestamp(),:from)
          where practice_id=:p and phase='INSTALLING' and incident is null and fence is null and next_at=:until
            and next_at>greatest(clock_timestamp(),:from)
          """).param("p",practice).param("until",java.sql.Timestamp.from(wait.until))
          .param("from",java.sql.Timestamp.from(wait.from)).update();
      long end=System.nanoTime()+PATIENCE.toNanos();
      for(long left=PATIENCE.toMillis();left>0;left=(end-System.nanoTime())/1_000_000) {
        // Negative while a reading is running.
        var due=db.sql("""
            select case when fence is not null then -1
              else greatest(0,ceil(extract(epoch from next_at-clock_timestamp())*1000)) end::bigint
            from ouf_onboarding.csv_execution where practice_id=:p and phase='INSTALLING' and incident is null
            """).param("p",practice).query(Long.class).optional();
        if(due.isEmpty() || due.get()>left) return;
        if(due.get()==0) poll();
        Thread.sleep(Math.max(50,due.get()));
      }
    } catch(InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw pending();
    } finally { askers.release(); }
  }

  /** One step of the practice that has been due for the longest time. False when none is due. */
  private boolean step() {
    var rows=db.sql("""
        with pending as (
          select x.practice_id from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
          where p.tenant_id=:t and ((case when p.codelist_selection::jsonb#>>'{extensions,0}'='ouf.codelist.v3' then :third else :joint end) or x.phase not in (:renewable) or p.codelist_selection is null
              or exists(select from ouf_onboarding.csv_codelist_revocation where practice_id=p.practice_id)) and (:typed or not exists
              (select from ouf_onboarding.csv_reader_proofs rp where rp.practice_id=p.practice_id))
            and incident is null and (phase in (:workers) or phase in ('INSTALLED','EXECUTING') and
              (reissue is not null or proof_generation=0 and started_at+interval '24 hours'<=clock_timestamp()
                or (facts::jsonb->>'expiresAt')::timestamptz<=clock_timestamp()
                or (proofs::jsonb#>>'{items,0,expiresAt}')::timestamptz<=clock_timestamp()
                or (proofs::jsonb#>>'{items,1,expiresAt}')::timestamptz<=clock_timestamp()
                or coalesce(technical::jsonb->>'expiresAt',pair::jsonb#>>'{grant,expiresAt}')::timestamptz<=clock_timestamp()))
            and next_at<=clock_timestamp() and (lease_until is null or lease_until<=clock_timestamp())
          order by next_at,x.practice_id limit 1 for update of x skip locked
        )
        update ouf_onboarding.csv_execution x set fence=gen_random_uuid(),attempts=least(128,attempts+1),
          reader_claim=case when :typed and exists (
            select from ouf_onboarding.csv_reader_proofs rp where rp.practice_id=x.practice_id
          ) then gen_random_uuid() else x.reader_claim end,
          lease_until=clock_timestamp()+interval '90 seconds'
        from pending k,ouf_onboarding.csv_practice p where k.practice_id=x.practice_id and p.practice_id=k.practice_id
        returning %s,p.source_id,p.staging_ref,p.tenant_id,p.list_version,p.base_practice,p.opening
        """.formatted(RowCsvFrozen.COLUMNS)).param("t",tenant).param("typed",practice!=null && practice.typedEnabled()).param("joint",jointEnabled).param("third",thirdEnabled)
        .param("renewable",RENEWABLE).param("workers",RowCsvFlow.workers()).query().listOfRows();
    if(rows.isEmpty()) return false;
    var r=rows.getFirst();
    var w=new Work((UUID)r.get("practice_id"),(UUID)r.get("publication_id"),(UUID)r.get("fence"),
        (String)r.get("source_id"),(String)r.get("phase"),(int)r.get("attempts"),r);
    try {
      process(w);
    } catch(RuntimeException failure) {
      if(failure instanceof SourceApiFetchPort.Failure f && f.httpStatus()>=400) {
        String stage=Objects.toString(w.row.get("reissue"),w.phase);
        LOG.warn("CSV_RUN_RESPONSE phase={} stage={} service={} status={} code={}",w.phase,stage,
            switch(stage) {
              case "APPROVED" -> "Semantic";
              case "PREFLIGHT" -> "Ingestion";
              case "CHECKING" -> "Ingestion/UDP";
              default -> "UDP";
            },f.httpStatus(),RowRetry.content(f.reason())?f.reason():f.code());
      }
      String closed=closure(w.id);
      String installation=failure instanceof RowRetry.Definitive?installIncident(failure.getMessage()):null;
      if(installation==null && failure instanceof SourceApiFetchPort.Failure && RowRetry.closes(failure))
        installation=RowRetry.tooLarge(failure)?TOO_LARGE:"INVALID";
      if(closed==null && installation!=null && Set.of("PUBLISHED","INSTALLING","INSTALLED").contains(w.phase)) {
        stopInstallation(w.row,installation,w.fence);
        return true;
      }
      if(closed==null && RowRetry.closes(failure)) {
        closed=LIMITS.containsKey(failure.getMessage()) ||
            Set.of("CONTENT_CHANGED","VETO_CONFIRMED","VOCABULARY","SUPERSEDED","DUPLICATE","CSV_INCOMPATIBLE",BASE_CHANGED)
            .contains(failure.getMessage())?failure.getMessage():"INVALID";
        if (failure instanceof SourceApiFetchPort.Failure && CodelistProfiles.joint(doc(w.row,"facts")))
          closed="CSV_INCOMPATIBLE";
        if(RowRetry.tooLarge(failure)) closed=TOO_LARGE;
      }
      // Only failures of this phase: the total of past passes would turn a first wait into the longest one.
      var since=w.row.get("waiting_since") instanceof java.sql.Timestamp at?at.toInstant():Instant.now();
      long wait=RowRetry.executionDelay((int)w.row.get("failures"),failure,Duration.between(since,Instant.now()));
      var settled=db.sql("""
          update ouf_onboarding.csv_execution set fence=null,lease_until=null,incident=:closed,
            failures=failures+case when cast(:reason as text)='PENDING' then 0 else 1 end,
            waiting_reason=:reason,waiting_since=case when waiting_reason=:reason then coalesce(waiting_since,clock_timestamp())
              else clock_timestamp() end,
            next_at=clock_timestamp()+make_interval(secs=>:wait)
          where practice_id=:p and fence=:f and lease_until>clock_timestamp() and incident is null returning next_at
          """).param("wait",wait).param("closed",closed,java.sql.Types.VARCHAR).param("reason",RowRetry.reason(failure))
          .param("p",w.id).param("f",w.fence).query(java.sql.Timestamp.class).optional();
      var asked=RowRetry.asked(failure);
      if(settled.isPresent() && closed==null && "INSTALLING".equals(w.phase) && asked!=null) {
        var until=settled.get().toInstant();
        waits.put(w.id,new Wait(until,until.minusSeconds(Math.max(0,wait-asked.toSeconds()))));
      }
      if(settled.isPresent() && closed==null && failure instanceof SourceApiFetchPort.Failure f && f.httpStatus()==0 && RowRetry.malformed(f))
        LOG.error("CSV_RUN_REQUEST_REFUSED phase={} action=CHECK_SERVICE_CONTRACTS",w.phase);
      if(settled.isPresent() && closed!=null && LIMITS.containsKey(closed))
        warnLimit(w.phase,closed);
      else if(settled.isPresent() && closed!=null)
        LOG.warn("CSV_RUN_HELD phase={} reason={} action=CHECK_REFUSAL",w.phase,closed);
    }
    return true;
  }

  // A later practice counts from its publication, the first effect outside, and only if it has not been closed before
  // its receipt: one that fails its checks never stops an earlier one that is still good.
  private static final String SUPERSEDED="""
      exists(
            select from ouf_onboarding.csv_practice n join ouf_onboarding.csv_execution y using(practice_id)
            join ouf_onboarding.approval_challenge d on d.challenge_id=y.challenge_id and d.status='CONFIRMED'
            join ouf_onboarding.managed_file_asset b on b.asset_id=n.asset_id
            where (n.tenant_id,n.issuer,n.subject_id,b.content_hash)=(p.tenant_id,p.issuer,p.subject_id,a.content_hash)
              and n.source_id<>p.source_id
              and n.practice_id<>p.practice_id and d.confirmed_at>c.confirmed_at
              and (y.receipt_id is not null or y.phase not in ('APPROVED','PREFLIGHT','CHECKING','BLOCKED') and (%s) is null))
      """.formatted(CLOSURE.formatted("n.practice_id"));

  /**
   * The same owner confirmed the same content again. The receipt of the lot decides which practice counts: UDP
   * promotes only after Onboarding has recorded it. Without it nothing is visible and the later one wins.
   * With it the earlier one wins, and the later one says so.
   */
  private static final String REPLACED=
      "x.receipt_id is null and x.observed_head is null and x.phase not in ('PROMOTING','VISIBLE','BLOCKED') and "+SUPERSEDED;

  private static final String SAME_FILE="""
      from ouf_onboarding.csv_practice p,ouf_onboarding.managed_file_asset a,ouf_onboarding.approval_challenge c
      where p.practice_id=x.practice_id and a.asset_id=p.asset_id and c.challenge_id=x.challenge_id and p.tenant_id=:t
      """;

  private void supersede(UUID practice) {
    db.sql("update ouf_onboarding.csv_execution x set incident='SUPERSEDED',fence=null,lease_until=null "+SAME_FILE
        +" and x.incident is null and "+REPLACED+" and (cast(:p as uuid) is null or x.practice_id=:p)")
        .param("t",tenant).param("p",practice,java.sql.Types.OTHER).param("passing",PASSING).update();
  }

  // The practices of the same owner with the same content, confirmed before this one. One that still has no
  // decision comes after all of them.
  private List<UUID> earlier(UUID practice) {
    return db.sql("""
        select o.practice_id from ouf_onboarding.csv_practice p join ouf_onboarding.managed_file_asset a using(asset_id)
        left join ouf_onboarding.csv_execution x on x.practice_id=p.practice_id
        left join ouf_onboarding.approval_challenge c on c.challenge_id=x.challenge_id
        join ouf_onboarding.csv_practice o on (o.tenant_id,o.issuer,o.subject_id)=(p.tenant_id,p.issuer,p.subject_id)
          and o.source_id<>p.source_id
        join ouf_onboarding.managed_file_asset f on f.asset_id=o.asset_id and f.content_hash=a.content_hash
        join ouf_onboarding.csv_execution y on y.practice_id=o.practice_id
        join ouf_onboarding.approval_challenge d on d.challenge_id=y.challenge_id and d.status='CONFIRMED'
          and (x.practice_id is null or d.confirmed_at<=c.confirmed_at)
        where p.practice_id=:p order by d.confirmed_at,o.practice_id
        """).param("p",practice).query(UUID.class).list();
  }

  // A version whose place has been taken by another one is no longer published.
  private boolean inPhase(UUID practice,String phase) {
    return db.sql("""
        select x.phase=:phase and v.state<>'SUPERSEDED' from ouf_onboarding.csv_execution x
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id where x.practice_id=:p
        """).param("p",practice).param("phase",phase).query(Boolean.class).single() && closure(practice)==null;
  }

  /** A new version replaces exactly the one that the person has seen. Another promotion in between closes this run. */
  private void requireBase(Work w) {
    if(w.row.get("base_practice")==null) return;
    RowRetry.same(db.sql("""
        select exists(select from ouf_onboarding.published_configuration c
          join ouf_onboarding.onboarding_version v using(onboarding_version_id)
          join ouf_onboarding.row_mapping_bundle b on b.publication_id=c.publication_id
          where c.source_id=:s and c.onboarding_version_id=:base and c.active and v.state='ACTIVE' and b.bundle_ref=:ref)
        """).param("s",w.source).param("base",w.row.get("base_practice"))
        .param("ref",doc(w.row,"opening").at("/destination/basePublicationRef").asText()).query(Boolean.class).single(),BASE_CHANGED);
  }

  /** In the transaction that sees the promotion: the source moves to this version and the ones prepared on its base stop. */
  private void replace(Work w) {
    if(w.row.get("base_practice")==null) return;
    requireBase(w);
    var ids=Map.<String,Object>of("s",w.source,"p",w.id,"base",w.row.get("base_practice"));
    db.sql("update ouf_onboarding.published_configuration set active=false where source_id=:s and onboarding_version_id=:base")
        .params(ids).update();
    require(db.sql("""
        update ouf_onboarding.published_configuration set active=true where source_id=:s and onboarding_version_id=:p and not active
        """).params(ids).update()==1,"CSV_PROMOTION");
    require(db.sql("""
        update ouf_onboarding.onboarding_version set state='SUPERSEDED',updated_at=clock_timestamp()
        where source_id=:s and onboarding_version_id=:base and state='ACTIVE'
        """).params(ids).update()==1,"CSV_PROMOTION");
    db.sql("""
        update ouf_onboarding.csv_execution x set incident='BASE_CHANGED',fence=null,lease_until=null
        from ouf_onboarding.csv_practice p where p.practice_id=x.practice_id and p.source_id=:s and p.base_practice=:base
          and p.practice_id<>:p and x.phase not in ('VISIBLE','BLOCKED') and x.incident is null
        """).params(ids).update();
  }

  @Value("${ouf.onboarding.row-model.references-enabled:false}") private boolean referencesEnabled;

  private void promote(Work w,String extra,JsonNode head) {
    replace(w);
    transition(w,RowCsvFlow.PROMOTION,",visible_head=:h,visible_at=clock_timestamp()"+extra,Map.of("h",canonical(head)));
    if(referencesEnabled) db.sql("""
        insert into ouf_onboarding.csv_reference_wake(tenant_id,practice_id)
        select tenant_id,practice_id from ouf_onboarding.csv_practice where practice_id=?
        """).param(w.id).update();
    if(w.row.get("opening")!=null) practice.promoted(w.id);
  }

  /**
   * The content is already published by an earlier practice of the same owner, which is still good. Known from the
   * file alone, so the person is told before any work. An earlier one that is still running, stopped or withdrawn
   * does not count. The practices of other people are never considered, nor mentioned.
   */
  boolean alreadyPublished(UUID practice) {
    return previousPublication(practice).isPresent();
  }

  Optional<UUID> previousPublication(UUID practice) {
    return earlier(practice).stream().filter(other->inPhase(other,"VISIBLE")).findFirst();
  }

  /** The page of the previous publication exists only when both functions are on. */
  Map<String,Object> duplicate() {
    return SourceApiNext.blocked("CSV_DUPLICATE","OPERATOR",List.of(),stopped(linked()?"DUPLICATE_LINKED":"DUPLICATE",false));
  }

  // As seen by a later one that has not published anything yet. This is the check that counts when two run together.
  private void requireFirst(Work w) {
    for(var other:earlier(w.id)) {
      RowRetry.same(!inPhase(other,"VISIBLE"),"DUPLICATE");
      if(inPhase(other,"PROMOTING")) throw pending(); // Its result is about to be known.
    }
  }

  private boolean superseded(UUID practice) {
    return db.sql("""
        select %s from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
        join ouf_onboarding.managed_file_asset a using(asset_id)
        join ouf_onboarding.approval_challenge c on c.challenge_id=x.challenge_id where x.practice_id=:p
        """.formatted(SUPERSEDED)).param("p",practice).param("passing",PASSING).query(Boolean.class).single();
  }

  static String installIncident(String code) {
    if(RowControlGateway.INSTALL_HELD.equals(code)) return code;
    String prefix=RowControlGateway.INSTALL_HELD+":";
    if(!code.startsWith(prefix)) return null;
    String reason=code.substring(prefix.length());
    return switch(reason) {
      case "REVOKED","UDP_LOT_REVOKED" -> "REVOKED";
      case "UDP_LOT_SUPERSEDED" -> "SUPERSEDED";
      case "UDP_LOT_CONSENT_EXPIRED" -> "CONSENT_EXPIRED";
      default -> RowControlGateway.INSTALL_REASONS.contains(reason)?code:null;
    };
  }

  private String installationMessage(UUID base) {
    String effect=base==null?"Nessun dato di questo elenco è stato pubblicato."
        :db.sql("select exists(select from ouf_onboarding.published_configuration where onboarding_version_id=:p and active)")
            .param("p",base).query(Boolean.class).single()
            ?"La versione precedente resta pubblicata e consultabile."
            :"Questa versione non è stata pubblicata.";
    return "Un controllo di ouf ha fermato il caricamento. Il problema potrebbe non dipendere dal file. "
        +"Il caricamento non riprenderà da solo. "+effect+" Ricarica il file. Se succede di nuovo, "
        +"avvisa l’amministratore.";
  }

  // The rejection is evidence only for this attestation, before a grant. A concurrent grant or renewal wins.
  private void stopInstallation(Map<String,Object> row,String incident,UUID fence) {
    db.sql("""
        with stopped as (
          update ouf_onboarding.csv_execution set incident=:reason,fence=null,lease_until=null,waiting_reason=null,waiting_since=null
          where practice_id=:p and phase=:phase and phase in ('PUBLISHED','INSTALLING','INSTALLED')
            and incident is null and pair is null and receipt_id is null and proof_generation=:generation
            and routes_binding=:binding and fence is not distinct from :f and (fence is null or lease_until>clock_timestamp())
          returning publication_id
        )
        update ouf_onboarding.published_configuration set active=false
        where active and publication_id in (select publication_id from stopped)
        """).param("reason",incident).param("p",row.get("practice_id")).param("phase",row.get("phase"))
        .param("generation",row.get("proof_generation")).param("binding",row.get("routes_binding"))
        .param("f",fence,java.sql.Types.OTHER).update();
  }

  // What the person can do depends on what has happened to the other practice in the meantime.
  private String stopped(UUID practice,String reason,boolean published) {
    if("SUPERSEDED".equals(reason) && !superseded(practice))
      return "Questa pratica è stata sostituita da una più recente con lo stesso file, che poi si è fermata prima di "
          +"pubblicare i dati. Ricarica il file per aprire una nuova pratica.";
    if("DUPLICATE".equals(reason) && !alreadyPublished(practice))
      return "Da questa pratica non è stato pubblicato nulla, perché i dati erano già pubblicati da una tua pratica precedente. "
          +"Quella pubblicazione è stata ritirata: ora puoi ricaricare il file per aprire una nuova pratica.";
    if(TOO_LARGE.equals(reason))
      return tooLarge(db.sql("""
          select (source_document::jsonb#>>'{observed,rowCount}')::bigint from ouf_onboarding.csv_practice where practice_id=:p
          """).param("p",practice).query(Long.class).optional().orElse(0L));
    return stopped("DUPLICATE".equals(reason) && linked()?"DUPLICATE_LINKED":reason,published);
  }

  private boolean linked() { return publishedData && visibilityEnabled; }

  // Time alone never closes a run that can still be completed.
  private void maintain() {
    // Loading the file again was the only way out. If the owner did it, reopening would publish the same data twice.
    db.sql("""
        update ouf_onboarding.csv_execution x set next_at=clock_timestamp(),incident=case when %s then 'SUPERSEDED' end
        %s and incident in (:passing) and not (incident='VETO' and exists(
          select from ouf_onboarding.row_mapping_bundle b where b.publication_id=x.publication_id))
        """.formatted(REPLACED,SAME_FILE)).param("t",tenant).param("passing",PASSING).update();
    supersede(null);
    // Half of the day gone before any publication: compile and check again with a new day. Same approval,
    // new references. The consumers always receive a publication with most of its validity ahead.
    db.sql("""
        update ouf_onboarding.csv_execution x set phase='APPROVED',started_at=clock_timestamp(),
          next_at=case when waiting_reason in ('ACCESS','CONFIGURATION') then next_at else clock_timestamp() end,
          candidate=null,facts=null,proofs=null,scope_hash=null,routes_binding=null,fence=null,lease_until=null
        from ouf_onboarding.csv_practice p where p.practice_id=x.practice_id and p.tenant_id=:t
          and incident is null and phase in (:renewable) and (lease_until is null or lease_until<=clock_timestamp())
          and (started_at+interval '12 hours'<=clock_timestamp()
            or started_at+((facts::jsonb->>'expiresAt')::timestamptz-started_at)/2<=clock_timestamp())
        """).param("t",tenant).param("renewable",RENEWABLE).update();
    // Old EXPIRED marked a technical deadline. Preserve all vetoes and the original run.
    db.sql("""
        update ouf_onboarding.csv_execution x set incident=null,next_at=clock_timestamp()
        from ouf_onboarding.csv_practice p where p.practice_id=x.practice_id and p.tenant_id=:t
          and incident='EXPIRED' and facts is not null and proofs is not null and phase in ('PUBLISHED','INSTALLING','INSTALLED','EXECUTING','PROMOTING')
          and (lease_until is null or lease_until<=clock_timestamp())
        """).param("t",tenant).update();
    // Normally done by the activation itself. This covers a policy activated by the previous version.
    try { registry.confirmCsvReads(); }
    catch(RuntimeException later) { LOG.warn("CSV_CONFIRMATION_DELAYED cause={}",later.getClass().getSimpleName()); }
    followRoutes();
  }

  /**
   * Route changes do not extend existing proofs. New decisions still require the current policy and approval.
   */
  private void followRoutes() {
    if(transport==null) return;
    for(var run:db.sql("""
        select x.practice_id,p.source_id,x.routes_binding from ouf_onboarding.csv_execution x
        join ouf_onboarding.csv_practice p using(practice_id)
        where p.tenant_id=:t and x.incident is null and x.routes_binding is not null and x.facts is not null
          and x.phase in ('PUBLISHED','INSTALLING','INSTALLED','EXECUTING','PROMOTING')
        """).param("t",tenant).query().listOfRows()) {
      try {
        var route=route(tenant,(String)run.get("source_id"),false);
        if(route.accepts(run.get("routes_binding"))) continue;
        db.sql("""
            update ouf_onboarding.csv_execution set routes_binding=:new,failures=0,next_at=clock_timestamp()
            where practice_id=:p and routes_binding=:old and incident is null
              and phase in ('PUBLISHED','INSTALLING','INSTALLED','EXECUTING','PROMOTING')
              and (lease_until is null or lease_until<=clock_timestamp())
            """).param("new",route.binding()).param("old",run.get("routes_binding")).param("p",run.get("practice_id")).update();
      } catch(RuntimeException unavailable) {
        if(DatabaseFailure.classify(unavailable)!=DatabaseFailure.NONE) throw unavailable;
        // Not approved or not configured now: this run waits, the others go on.
        LOG.debug("CSV_ROUTES_UNAVAILABLE cause={}",unavailable.getClass().getSimpleName());
      }
    }
  }

  RowControlGateway.PreflightRoute rehearsalRoute(String ownerTenant,String source) {
    return route(ownerTenant,source,true);
  }

  private RowControlGateway.PreflightRoute route(String ownerTenant,String source,boolean rehearsal) {
    if(transport==null || tenant.isBlank() || !tenant.equals(ownerTenant) || !tenant.equals(envelopes.tenant())
        || reader.isBlank() || udp.isBlank() || reader.equals(udp))
      throw SourceApiService.failure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_COMPATIBILITY",false);
    var route=rehearsal?transport.rehearsalProfile(tenant,source):transport.csvProfile(tenant,source);
    if(route.profile()==null || !RowCsvGrant.CONTENT.equals(route.profile().fetchScope()))
      throw SourceApiService.failure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_COMPATIBILITY",false);
    return route;
  }

  @Value("${ouf.onboarding.row-model.codelist-v2-enabled:false}") private boolean jointEnabled;
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.codelist-v3-enabled:false}")
  private boolean thirdEnabled;

  private void enabled(JsonNode model) {
    var profile=CodelistProfiles.profile(model);
    require(profile==null || (CodelistProfiles.V3.equals(profile)?thirdEnabled:CodelistProfiles.V2.equals(profile)?jointEnabled:codesEnabled),"ROW_COMPATIBILITY");
  }

  private void verifyPreflight(ObjectNode candidate,ObjectNode facts) {
    verified(RowCsvFrozen.View.of(candidate),facts);
  }

  private static void verified(RowCsvFrozen.View frozen,ObjectNode facts) {
    var candidate=frozen.document();
    var mapping=candidate.required("mapping");
    CodelistProfiles.checkCandidate(candidate,false);
    profileFields(facts,P_FIELDS,CodelistProfiles.profile(mapping));
    require(frozen.hash().equals(text(facts,"candidateHash")) && frozen.evidenceHash().equals(text(facts,"evidenceHash"))
        && mapping.required("scope").equals(facts.get("scope")) && mapping.required("bundleHash").equals(facts.get("bundleHash"))
        && mapping.required("generation").equals(facts.get("generation")),"CSV_DRIFT");
  }

  boolean linksEnabled() { return practice!=null && practice.linksEnabled(); }
  boolean localKeyEnabled() { return practice!=null && practice.localKeyEnabled(); }

  // The stored file is read and its digest verified every time. Its rows are scanned again only if nobody has done it.
  private RowCsvChecked checked(RowCsvCompiler.Approval approval,byte[] raw) {
    boolean local=localKeyEnabled();
    RowCsvChecked.requireOriginal(approval.model().required("source"),raw);
    return readings.read(RowCsvChecked.key(approval,local),RowCsvChecked.class,()->RowCsvCompiler.check(approval,raw,local));
  }

  ObjectNode compile(RowCsvCompiler.Approval approval,byte[] raw) {
    require(!approval.links() || linksEnabled(),RowCsvLinks.INVALID);
    enabled(approval.model());
    var candidate=RowCsvCompiler.compile(compiler,approval,checked(approval,raw),localKeyEnabled());
    envelopes.measure(approval.practice(),approval.model().at("/source/sourceId").asText(),approval.practice(),approval.number(),
        candidate.at("/publication/checksum").asText(),canonical(candidate.get("publication"))).requireFits();
    return candidate;
  }

  private boolean current(Work w) {
    // During dispatch, publication and promotion the version is locked before checking x.
    practice.approved(tenant,w.id,w.source,
        org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
    return db.sql("""
        select exists(select from ouf_onboarding.csv_execution x
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id
          join ouf_onboarding.source s on s.source_id=v.source_id
          join ouf_onboarding.approval_challenge c on c.challenge_id=x.challenge_id
          where x.practice_id=:p and x.fence=:f and x.lease_until>clock_timestamp() and incident is null
            and x.phase=:phase and c.status='CONFIRMED' and s.status<>'DISABLED' and v.state in ('DRAFT','ACTIVE')
            and (x.phase in ('PUBLISHED','INSTALLING','INSTALLED','EXECUTING','PROMOTING')
              or (x.facts is null or (x.facts::jsonb->>'expiresAt')::timestamptz>clock_timestamp())
                and (x.pair is null or coalesce(x.technical::jsonb->>'expiresAt',x.pair::jsonb->'grant'->>'expiresAt')::timestamptz>clock_timestamp()))
            and not exists(select from ouf_onboarding.row_lot_outcome o join ouf_onboarding.row_lot_conflict k using(lot_key)
              where o.receipt_id=x.receipt_id)
            and ouf_onboarding.row_withdrawal_head(:t,s.source_id)=0
            and not exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=s.source_id and closes)
            and not exists(select from ouf_onboarding.row_control_event where source_id=s.source_id and not allowed))
        """).param("t",tenant).param("p",w.id).param("f",w.fence).param("phase",w.phase).query(Boolean.class).single();
  }

  private void transition(Work w,RowCsvFlow event,String extra,Map<String,Object> params) {
    require(event.from.equals(w.phase),"CSV_PHASE");
    require(db.sql("update ouf_onboarding.csv_execution set phase=:next,lease_until=null,fence=null,failures=0,waiting_reason=null,"+
        "waiting_since=null,next_at=clock_timestamp()"+extra+
        " where practice_id=:id and fence=:f and phase=:phase and lease_until>clock_timestamp() and incident is null")
        .param("id",w.id).param("f",w.fence).param("phase",w.phase).param("next",event.to).params(params).update()==1,"CSV_FENCE");
  }

  /** Work in progress, here or elsewhere: whoever asked may look again soon. */
  static DomainFailure pending() { return pending(1); }

  private static DomainFailure pending(long seconds) {
    return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_PENDING","Controllo in corso",
        Map.of("retryable",true,"retryAfter",Math.max(1,seconds)));
  }

  // A second state machine beside the business phase. Never rewind the latter.
  private enum Reissue { PREFLIGHT, CHECKING, READERS, GRANT }

  static Instant validity(Map<String,Object> row) {
    var technical=doc(row,"technical");
    if(technical!=null) return instant(technical,"expiresAt");
    var pair=doc(row,"pair");
    return instant(pair==null?doc(row,"facts"):pair.required("grant"),"expiresAt");
  }

  private static boolean expired(Map<String,Object> row) {
    var now=Instant.now();
    if(((Number)row.get("proof_generation")).longValue()==0
        && !((java.sql.Timestamp)row.get("started_at")).toInstant().plus(Duration.ofDays(1)).isAfter(now)) return true;
    if(!instant(doc(row,"facts"),"expiresAt").isAfter(now)) return true;
    if(row.get("reissue")==null && row.get("pair")!=null
        && !validity(row).isAfter(now)) return true;
    // The old proofs are retained until both owners have answered.
    if(Set.of("PREFLIGHT","CHECKING").contains(Objects.toString(row.get("reissue"),""))) return false;
    var proofs=doc(row,"proofs").required("items");
    return !instant(proofs.get(0),"expiresAt").isAfter(now) || !instant(proofs.get(1),"expiresAt").isAfter(now);
  }

  private void advance(Work w,Reissue next,String extra,Map<String,Object> args) {
    require(db.sql("update ouf_onboarding.csv_execution set reissue=:stage,fence=null,lease_until=null,"+
        "waiting_reason=null,waiting_since=null,failures=0,next_at=clock_timestamp()"+extra+
        " where practice_id=:id and phase=:phase and fence=:f and incident is null and lease_until>clock_timestamp()")
        .param("stage",next==null?null:next.name(),java.sql.Types.VARCHAR).param("id",w.id)
        .param("phase",w.phase).param("f",w.fence).params(args).update()==1,"CSV_FENCE");
  }

  /**
   * UDP refuses a decision that arrives expired and its number stays free: the next one takes it. So the outcome of
   * the previous ones must be known before another is written.
   */
  private void settledByUdp(String ref) {
    if(db.sql("""
        select exists(select from ouf_onboarding.row_control_event e join ouf_onboarding.row_control_delivery d using(event_id)
          where e.bundle_ref=:r and e.allowed and d.recipient='UDP' and d.state<>'ACK' and d.absent_at is null
            and not exists(select from ouf_onboarding.row_live_decision l where l.event_id=e.event_id))
        """).param("r",ref).query(Boolean.class).single()) throw pending();
  }

  private void reissue(Work w,ObjectNode candidate,ObjectNode p,Profile profile) {
    String ref=text(p.get("scope"),"bundleRef");
    requireActive(w.source);
    authorizeCurrent(w.source,w.row);
    RowRetry.same(closure(w.id)==null,"CSV_CLOSED");
    RowRetry.same(db.sql("""
        select exists(select from ouf_onboarding.csv_execution x
          join ouf_onboarding.csv_practice p using(practice_id)
          join ouf_onboarding.managed_file_asset a using(asset_id)
          join ouf_onboarding.published_configuration pub on pub.publication_id=x.publication_id
            and (pub.active or ouf_onboarding.csv_preparing(pub.publication_id))
          join ouf_onboarding.row_mapping_check c on c.publication_id=x.publication_id and c.challenge_id=x.challenge_id
          join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id and d.decision='APPROVE'
          cross join lateral (select x.candidate::jsonb document offset 0) k
          where x.practice_id=:p and c.candidate_hash=:digest and a.staging_ref=p.staging_ref
            and d.decision_id::text=k.document#>>'{evidence,nativeDecision,decisionId}'
            and d.target_hash=k.document#>>'{mapping,configurationHash}'
            and pub.bundle=k.document->'publication' and a.content_hash=k.document#>>'{asset,fileHash}')
        """).param("p",w.id).param("digest",hash(candidate)).query(Boolean.class).single(),"CONTENT_CHANGED");
    var raw=storage.getObject().get((String)w.row.get("staging_ref"));
    try {
      CsvExecutionAccess.verifyCandidate(candidate,p,(String)w.row.get("staging_ref"));
      RowRetry.same(CsvComparison.sameFile(candidate.get("asset"),
          RowCsv.freeze(candidate.at("/evidence/model"),raw,RowCsvChoices.load(db,w.id)).asset()),"CONTENT_CHANGED");
    } catch(IllegalArgumentException | SecurityException invalid) {
      if (invalid instanceof IllegalArgumentException && CodelistProfiles.joint(p)) throw invalid;
      throw new RowRetry.Definitive("CONTENT_CHANGED");
    }
    if(expired(w.row)) {
      var until=profile.limit(Instant.now());
      for(var readerRole:MappingReader.values()) {
        var proof=registry.csvRoleRead(tenant,w.source,ref,readerRole).proof();
        if(proof==null || proof.grant().isBlank() || proof.revision()<1) throw new SecurityException();
        if(proof.expiresAt().isBefore(until)) until=proof.expiresAt();
      }
      var consent=db.sql("""
          select coalesce(consent_until,:until) from ouf_onboarding.approval_decision
          where challenge_id=:c and decision='APPROVE'
          """).param("c",w.row.get("challenge_id")).param("until",java.sql.Timestamp.from(until))
          .query(java.sql.Timestamp.class).single().toInstant();
      if(consent.isBefore(until)) until=consent;
      var fresh=RowCsvGrant.preflight(candidate,new Profile(profile.onboardingClient(),profile.gatewayCertificateSha256(),
          profile.fetchScope(),until),Instant.now());
      var original=p.deepCopy();
      for(String field:List.of("expiresAt","attestationExpiresAt")) original.set(field,fresh.required(field));
      // The consumers still hold the previous identity. It is a wait: the approved content has not changed.
      for(String field:List.of("onboardingClient","gatewayCertificateSha256"))
        require(original.required(field).equals(fresh.required(field)),"CSV_ROUTES");
      RowRetry.same(original.equals(fresh),"CONTENT_CHANGED");
      tx.executeWithoutResult(status->{
        lock(w.source);
        require(current(w),"CSV_FENCE");
        authorizeCurrent(w.source,w.row);
        db.sql("""
            insert into ouf_onboarding.csv_proof_history(practice_id,proof_generation,facts,proofs,pair,technical)
            select practice_id,proof_generation,facts,proofs,pair,technical from ouf_onboarding.csv_execution where practice_id=:p
            """).param("p",w.id).update();
        advance(w,Reissue.PREFLIGHT,",facts=:facts,proof_generation=proof_generation+1",Map.of("facts",canonical(fresh)));
      });
      return;
    }
    switch(Reissue.valueOf((String)w.row.get("reissue"))) {
      case PREFLIGHT -> {
        transport.csvCall(tenant,w.source,"ONBOARDING","INGESTION_RUNTIME","PREFLIGHT",p,()->current(w));
        advance(w,Reissue.CHECKING,"",Map.of());
      }
      case CHECKING -> {
        settledByUdp(ref);
        var proofs=checks(w,candidate,p);
        RowRetry.same(proofs.at("/1/attestationRef").equals(doc(w.row,"proofs").at("/items/1/attestationRef")),
            "CONTENT_CHANGED");
        tx.executeWithoutResult(status->{
          lock(w.source);
          require(current(w),"CSV_FENCE");
          authorizeCurrent(w.source,w.row);
          requireActive(w.source);
          settledByUdp(ref);
          var until=Collections.min(List.of(instant(p,"expiresAt"),instant(proofs.get(1),"expiresAt")));
          db.sql("update ouf_onboarding.csv_execution set proofs=:proofs where practice_id=:p and fence=:f")
              .param("proofs",canonical(JSON.createObjectNode().set("items",proofs))).param("p",w.id).param("f",w.fence).update();
          reconcileInstall(w,candidate,proofs,ref,until);
          db.sql("""
              insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
                stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until)
              select gen_random_uuid(),tenant_id,source_id,bundle_ref,producer,operation,stream,sequence+1,version_id,
                authority_version+1,decision_ref,true,clock_timestamp(),:until
              from ouf_onboarding.row_control_event where bundle_ref=:r and operation='PUBLISH' and allowed
                and not exists(select from ouf_onboarding.row_live_decision where bundle_ref=:r and operation='PUBLISH')
              order by sequence desc limit 1
              """).param("r",ref).param("until",java.sql.Timestamp.from(until)).update();
          advance(w,Reissue.READERS,"",Map.of());
        });
      }
      case READERS -> {
        settledByUdp(ref);
        readers(w,p);
        advance(w,w.row.get("pair")==null?null:Reissue.GRANT,"",Map.of());
      }
      case GRANT -> observeAll(w.source,w.row,doc(w.row,"request_body"),List.of("ONBOARDING","AUTHORIZATION"),w,null);
    }
  }

  private void reconcileInstall(Work w,ObjectNode candidate,JsonNode proofs,String ref,Instant until) {
    var prior=db.sql("""
        select j.event_id,d.state,d.absent_at,d.reason,j.fresh_until>clock_timestamp() live
        from ouf_onboarding.row_lot_command j join ouf_onboarding.row_lot_delivery d using(event_id)
        where j.bundle_ref=:r and j.operation='INSTALL' and not exists(
          select from ouf_onboarding.row_lot_command n where n.replaces=j.event_id) for update of d
        """).param("r",ref).query().singleRow();
    RowRetry.same(!"INVALID".equals(prior.get("reason")),"VETO_CONFIRMED");
    if("ACK".equals(prior.get("state")) || Boolean.TRUE.equals(prior.get("live"))) return;
    if(prior.get("absent_at")==null) throw pending();
    RowRetry.same(Set.of("PUBLISHED","INSTALLING").contains(w.phase),"CSV_INSTALL");
    var archive=candidate.deepCopy();
    ((ObjectNode)archive.required("evidence")).set("attestations",proofs);
    RowLotCommands.enqueue(db,RowLotCommands.install(UUID.randomUUID(),archive,archive.get("asset")),
        "INSTALL",ref+":"+w.row.get("proof_generation"),until,(UUID)prior.get("event_id"));
  }

  private JsonNode check(Work w,String to,ObjectNode candidate) {
    return transport.csvCall(tenant,w.source,"ONBOARDING",to,"CHECK",candidate,()->current(w));
  }

  private JsonNode checks(Work w,ObjectNode candidate,ObjectNode p) {
    verifyPreflight(candidate,p);
    var proofs=RowBothChecks.ask(()->compatible("INGESTION_RUNTIME",check(w,"INGESTION_RUNTIME",candidate),candidate,p),
        ()->compatible("UDP",check(w,"UDP",candidate),candidate,p));
    RowGateway.verify(proofs,candidate.get("mapping"));
    return proofs;
  }

  private static JsonNode compatible(String from,JsonNode proof,ObjectNode candidate,ObjectNode p) {
    CodelistProfiles.expect(proof,CodelistProfiles.selected(p));
    require(from.equals(text(proof,"consumer")) && proof.path("compatible").isBoolean(),"CSV_CHECK");
    boolean joint=CodelistProfiles.joint(p);
    if (!joint) RowRetry.same(proof.get("compatible").booleanValue(),"CSV_INCOMPATIBLE");
    if (joint) {
      require(proof.size()==8 && instant(proof,"expiresAt").isAfter(Instant.now()),"CSV_CHECK");
      for (String key:List.of("configurationHash","configRevision","bundleHash"))
        require(candidate.required("mapping").required(key).equals(proof.get(key)),"CSV_CHECK");
    }
    if("INGESTION_RUNTIME".equals(from)) require(("ingestion:"+hash(candidate).substring(7)).equals(text(proof,"attestationRef"))
        && p.get("attestationExpiresAt").equals(proof.get("expiresAt")),"CSV_CHECK");
    else uuid(text(proof,"attestationRef"));
    if (joint) RowRetry.same(proof.get("compatible").booleanValue(),"CSV_INCOMPATIBLE");
    return proof;
  }

  private void readers(Work w,ObjectNode p) {
    for(var readerRole:MappingReader.values()) {
      var ref=p.at("/scope/bundleRef").asText();
      require(current(w),"CSV_FENCE");
      var current=registry.csvRoleRead(tenant,w.source,ref,readerRole);
      require(current(w),"CSV_FENCE");
      if(!registry.csvMapping(current.principal(),w.source,ref).allowed()) throw new SecurityException();
    }
  }

  private ObjectNode whole(Work w) { return RowCsvFrozen.whole(db,RowCsvFrozen.key(w.row)); }

  /**
   * What Semantic publishes now. It refuses the question itself when it publishes between the reading of the catalog and
   * that of the terms: a wait, and the next attempt reads both again. Only an answer can say that the approval has changed.
   */
  private static <T> T published(java.util.function.Supplier<T> question) {
    try { return question.get(); }
    catch(DomainFailure translated) {
      if(translated.getCause() instanceof SourceApiFetchPort.Failure original && original.httpStatus()!=0) throw original;
      throw translated;
    }
    catch(SourceApiFetchPort.Failure refused) {
      if(refused.httpStatus()!=0 || !RowRetry.closes(refused)) throw refused;
      throw RowSemantic.translated(refused,RowSemantic.READ);
    }
  }

  private void process(Work w) {
    require(current(w),"CSV_AUTHORITY");
    if(RENEWABLE.contains(w.phase)) {
      requireFirst(w);
      requireBase(w);
    }
    transport.requirePreparation(tenant,w.source);
    var route=route(tenant,w.source,false);
    if(RENEWABLE.contains(w.phase) && !route.accepts(w.row.get("routes_binding"))) {
      restart(w);
      return;
    }
    require(route.accepts(w.row.get("routes_binding")),"CSV_ROUTES");
    if("APPROVED".equals(w.phase)) {
      var row=db.sql("""
          select d.decision_id,d.config_revision,d.target_hash,d.consent_until,d.csv_open_links_v1,r.term_configuration,c.model,c.manifest,c.receipt_id,
            b.batch_id,k.document,x.started_at,rp.transport reader_transport,o.outcome_hash
          from ouf_onboarding.csv_execution x
          join ouf_onboarding.csv_review r using(practice_id,challenge_id)
          join ouf_onboarding.csv_receipt c using(practice_id,revision)
          join ouf_onboarding.csv_revision v using(practice_id,revision)
          join ouf_onboarding.row_csv_binding b using(practice_id)
          join ouf_onboarding.csv_pin k on k.practice_id=x.practice_id and k.version=v.pin_version
          left join ouf_onboarding.csv_row_outcome o on o.practice_id=x.practice_id and o.revision=r.revision
          left join ouf_onboarding.csv_reader_proofs rp on rp.practice_id=x.practice_id
          join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id and d.decision='APPROVE'
            and d.onboarding_version_id=x.practice_id and (d.config_revision=r.review_version or exists(
              select from ouf_onboarding.csv_meaning_command m where m.practice_id=r.practice_id
                and m.challenge_id=r.challenge_id and m.revision=r.revision and m.version=d.config_revision
                and m.outcome='CONFIRMED'))
          where x.practice_id=:p and (:replaces or not exists(select from ouf_onboarding.published_configuration where source_id=:s))
          """).param("p",w.id).param("s",w.source).param("replaces",w.row.get("base_practice")!=null).query().singleRow();
      var model=doc(row,"model");
      var pin=doc(row,"document");
      boolean typed=pin.has("typedColumns");
      if (typed)
        RowRetry.same(practice.typedEnabled() && RowCsvReaderBinding.present(model),"CSV_INCOMPATIBLE");
      var terms=doc(row,"term_configuration");
      var release=published(()->CodelistProfiles.joint(pin)?CodelistProfiles.catalog(semantic,pin,tenant,typed,typed)
          :typed?semantic.readerCatalog(tenant,true):semantic.catalog(tenant));
      RowRetry.same(tenant.equals(text(model,"tenant"))
          && w.source.equals(model.at("/source/sourceId").asText()),"CSV_DRIFT");
      var cfg=JSON.createObjectNode().put("batchId",row.get("batch_id").toString()).put("receiptRef",row.get("receipt_id").toString());
      cfg.set("model",model);
      cfg.set("pin",pin);
      cfg.set("configuration",terms);
      var choices=RowCsvChoices.load(db,w.id);
      RowCsvRows.bind(cfg,choices,(String)row.get("outcome_hash"));
      var opening=doc(w.row,"opening");
      practice.bindVersion(cfg,w.id,model,opening);
      RowRetry.same(hash(cfg).equals(row.get("target_hash")),"CSV_CONFIGURATION");
      RowRetry.same(RowCsvTerms.unchanged(model,pin,terms,release,localKeyEnabled(),
          request->published(()->semantic.terms(tenant,request))),
          "VOCABULARY");
      var approved=new RowCsvCompiler.Approval(w.id,(UUID)w.row.get("challenge_id"),(UUID)row.get("decision_id"),
          hash(cfg),((Number)row.get("config_revision")).intValue(),model,doc(row,"manifest"),terms,
          text(pin,"generation"),(String)w.row.get("staging_ref"),((java.sql.Timestamp)row.get("started_at")).toInstant(),
          practice.environment(),practice.policy(),pin.at("/typedColumns/proofHash").textValue(),
          row.get("reader_transport")==null?null:RowCsvReaderProofs.PartialRule.of(doc(row,"reader_transport")),Boolean.TRUE.equals(row.get("csv_open_links_v1")),
          choices,(String)row.get("outcome_hash"),(int)w.row.get("list_version"),
          practice.version(w.id,model,opening));
      require(current(w) && route.binding().equals(transport.csvProfile(tenant,w.source).binding()),"CSV_FENCE");
      transport.requirePreparation(tenant,w.source);
      var raw=storage.getObject().get(approved.staging());
      ObjectNode candidate;
      try { candidate=compile(approved,raw); }
      catch(IllegalArgumentException invalid) {
        if (CodelistProfiles.joint(pin)) throw invalid;
        throw new RowRetry.Definitive(invalid.getMessage());
      }
      catch(DomainFailure invalid) {
        if ("CSV_FILE_CHANGED".equals(invalid.code())) throw new RowRetry.Definitive("CONTENT_CHANGED");
        if(!RuntimePublicationEnvelope.TOO_LARGE.equals(invalid.code())) throw invalid;
        throw new RowRetry.Definitive(invalid.code());
      }
      var profile=route.profile();
      var until=profile.limit(Instant.now());
      if(row.get("consent_until") instanceof java.sql.Timestamp consent && consent.toInstant().isBefore(until))
        until=consent.toInstant();
      String ref=candidate.at("/mapping/scope/bundleRef").asText();
      for(var readerRole:MappingReader.values()) {
        require(current(w),"CSV_FENCE");
        var current=registry.csvRoleRead(tenant,w.source,ref,readerRole,w.id);
        var proof=current.proof();
        if(proof==null || proof.grant().isBlank() || proof.revision()<1 || !proof.expiresAt().isAfter(Instant.now()))
          throw new SecurityException();
        if(proof.expiresAt().isBefore(until)) until=proof.expiresAt();
      }
      var p=RowCsvGrant.preflight(candidate,new Profile(profile.onboardingClient(),profile.gatewayCertificateSha256(),
          profile.fetchScope(),until),Instant.now());
      require(current(w) && instant(p,"expiresAt").isAfter(Instant.now()),"CSV_AUTHORITY");
      transition(w,RowCsvFlow.COMPILE,",candidate=:c,facts=:p,scope_hash=:h,routes_binding=coalesce(routes_binding,:rb)",
          Map.of("rb",route.binding(),"c",canonical(candidate),"p",canonical(p),"h",hash(p.get("scope")).substring(7)));
      readings.close(w.id);
      return;
    }
    // Without the digests of the rows. Only the steps that send or verify them read the whole candidate.
    var frozen=RowCsvFrozen.view(db,readings,w.row);
    var candidate=frozen.document();
    var p=doc(w.row,"facts");
    if (CodelistProfiles.joint(p) || CodelistProfiles.jointProfile(CodelistProfiles.profile(candidate.get("mapping"))))
      verified(frozen,p);
    if (RENEWABLE.contains(w.phase))
      enabled(candidate.get("mapping"));
    RowRetry.same(frozen.hash().equals(text(p,"candidateHash")),"CSV_DRIFT");
    if (candidate.required("mapping").has(RowCsvLinks.FIELD) || candidate.at("/evidence/thsApproval").has(RowCsvLinks.FIELD)) {
      RowCsvLinks.verify(candidate.required("mapping"),candidate.required("evidence"));
      RowPublication.executionPins(candidate.required("publication"),candidate.required("mapping"),
          candidate.at("/evidence/manifest"),localKeyEnabled());
    }
    if(!RENEWABLE.contains(w.phase) && (w.row.get("reissue")!=null || !"PROMOTING".equals(w.phase) && expired(w.row))) {
      reissue(w,whole(w),p,route.profile());
      return;
    }
    switch(w.phase) {
      case "PREFLIGHT" -> {
        transport.csvCall(tenant,w.source,"ONBOARDING","INGESTION_RUNTIME","PREFLIGHT",p,()->current(w));
        transition(w,RowCsvFlow.PREFLIGHT_ACK,"",Map.of());
      }
      case "CHECKING" -> {
        var whole=whole(w);
        var guard=internet==null?null:internet.beforeVersion(w.source,whole.requiredAt("/evidence/model"));
        if(internet!=null && guard==null) throw pending();
        var proofs=checks(w,whole,p);
        tx.executeWithoutResult(status->{
          if(internet!=null) {
            lock(w.source);
            internet.checkVersion(w.source,guard);
          }
          publish(w,whole,p,proofs);
        });
      }
      case "PUBLISHED" -> {
        readers(w,p);
        transition(w,RowCsvFlow.READERS,"",Map.of());
      }
      case "INSTALLING" -> {
        acknowledged(p);
        var proofs=doc(w.row,"proofs").required("items");
        var installed=transport.csvCall(tenant,w.source,"ONBOARDING","UDP","INSTALLED",
            RowCsvGrant.installedQuery(p,proofs),()->current(w));
        verifyJob(installed,p,proofs.at("/1/attestationRef"),CodelistProfiles.selected(p));
        transition(w,RowCsvFlow.INSTALL_ACK,"",Map.of());
      }
      case "PROMOTING" -> {
        var event=db.sql("select artifact from ouf_onboarding.row_lot_outcome where receipt_id=:r")
            .param("r",w.row.get("receipt_id")).query(String.class).single();
        var outcome=parse(event.getBytes(StandardCharsets.UTF_8));
        var head=transport.csvCall(tenant,w.source,"ONBOARDING","UDP","HEAD",
            RowCsvGrant.headQuery(outcome.get("lot")),()->current(w));
        if(head.equals(doc(w.row,"request_body").get("base"))) {
          if(expired(w.row)) {
            reissue(w,whole(w),p,route.profile());
            return;
          }
          throw pending();
        }
        RowRetry.same(RowCsvGrant.promoted(outcome,head),"CSV_HEAD");
        require(current(w),"CSV_PROMOTION");
        tx.executeWithoutResult(status->{
          lock(w.source);
          require(current(w),"CSV_PROMOTION");
          authorizeCurrent(w.source,w.row);
          require(transport.csvProfile(tenant,w.source).accepts(w.row.get("routes_binding")),"CSV_PROMOTION");
          promote(w,"",head);
        });
      }
      default -> throw new IllegalStateException("CSV_STATE");
    }
  }

  // Nothing is published yet: with new routes, for instance after a renewed deadline, the same approval is
  // compiled and checked again at once, instead of waiting for half of the day to pass.
  private void restart(Work w) {
    require(db.sql("""
        update ouf_onboarding.csv_execution set phase='APPROVED',started_at=clock_timestamp(),next_at=clock_timestamp(),
          candidate=null,facts=null,proofs=null,scope_hash=null,routes_binding=null,fence=null,lease_until=null
        where practice_id=:p and fence=:f and lease_until>clock_timestamp() and incident is null and phase in (:renewable)
        """).param("p",w.id).param("f",w.fence).param("renewable",RENEWABLE).update()==1,"CSV_FENCE");
  }

  private void publish(Work w,ObjectNode candidate,ObjectNode facts,JsonNode proofs) {
    lock(w.source);
    require(current(w) && transport.csvProfile(tenant,w.source).accepts(w.row.get("routes_binding")),"CSV_FENCE");
    // Last moment without effects: the owner may have approved the same file again while this run was waiting.
    RowRetry.same(!superseded(w.id),"SUPERSEDED");
    requireBase(w);
    // This run has passed its checks: it takes the place of the earlier ones together with its publication, or not at
    // all. One that gets its receipt at this moment is found by requireFirst.
    for(var other:earlier(w.id)) db.sql("""
        update ouf_onboarding.csv_execution set incident='SUPERSEDED',fence=null,lease_until=null
        where practice_id=:p and (incident is null or incident in (:passing))
          and receipt_id is null and observed_head is null and phase not in ('PROMOTING','VISIBLE','BLOCKED')
        """).param("p",other).param("passing",PASSING).update();
    requireFirst(w);
    var evidence=(ObjectNode)candidate.get("evidence").deepCopy();
    evidence.set("attestations",proofs);
    var ref=text(evidence,"configurationHash");
    var args=Map.<String,Object>of("p",w.id,"s",w.source,"pub",w.publication,"hash",ref,
        "c",w.row.get("challenge_id"),"tenant",tenant);
    db.sql("""
        insert into ouf_onboarding.managed_onboarding_review(tenant_id,subject_id,command_key,request_hash,
          source_id,onboarding_version_id,challenge_id,configuration_hash,readiness_generation,readiness_phase)
        select :tenant,subject_id,command_key,request_hash,:s,:p,:c,:hash,1,'ACTIVE'
        from ouf_onboarding.csv_review where practice_id=:p and challenge_id=:c
        """).params(args).update();
    db.sql("""
        insert into ouf_onboarding.row_mapping_check(challenge_id,generation,candidate_hash,archive,publication_id)
        values(:c,1,:digest,:archive,:pub)
        """).params(args).param("digest",hash(candidate)).param("archive",canonical(evidence)).update();
    db.sql("update ouf_onboarding.csv_execution set proofs=:proofs where practice_id=:p")
        .param("p",w.id).param("proofs",canonical(JSON.createObjectNode().set("items",proofs))).update();
    require(db.sql("""
        update ouf_onboarding.onboarding_version set state='ACTIVE',configuration_hash=:hash,frozen_at=clock_timestamp()
        where onboarding_version_id=:p and source_id=:s and state='DRAFT' and lock_version=:version
        """).params(args).param("version",evidence.path("configRevision").longValue()+1).update()==1,"CSV_VERSION");
    db.sql("""
        insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,bundle_version,
          bundle,checksum,active,effective_from) values(:pub,:s,:p,:number,cast(:body as jsonb),:checksum,:active,clock_timestamp())
        """).params(args).param("number",w.row.get("list_version")).param("active",w.row.get("base_practice")==null).param("body",canonical(candidate.get("publication")))
        .param("checksum",candidate.at("/publication/checksum").asText()).update();
    db.sql("insert into ouf_onboarding.row_control_limits values(:tenant,:s,40,4,48) on conflict do nothing").params(args).update();
    publication.getObject().archivePublication(tenant,w.publication,candidate,proofs,Collections.min(List.of(instant(facts,"expiresAt"),
        instant(proofs.get(0),"expiresAt"),instant(proofs.get(1),"expiresAt"))),candidate.get("asset"));
    transition(w,RowCsvFlow.PUBLISH,"",Map.of());
  }

  private void lock(String source) {
    db.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(String.class).single();
    db.sql("select source_id from ouf_onboarding.source where source_id=:s and status<>'DISABLED' for update")
        .param("s",source).query(String.class).optional().orElseThrow(SecurityException::new);
  }

  private void acknowledged(ObjectNode p) {
    var state=db.sql("""
        select case when d.reason in ('INVALID','ACCESS','CONFIGURATION') then d.reason else d.state end
        from ouf_onboarding.row_lot_command j join ouf_onboarding.row_lot_delivery d using(event_id)
        where j.operation='INSTALL' and j.bundle_ref=:ref and d.recipient='UDP'
          and not exists(select from ouf_onboarding.row_lot_command n where n.replaces=j.event_id)
        """).param("ref",text(p.get("scope"),"bundleRef")).query(String.class).optional().orElseThrow(SecurityException::new);
    RowRetry.same(!"INVALID".equals(state),"VETO_CONFIRMED");
    if("ACCESS".equals(state)) throw new SecurityException();
    if("CONFIGURATION".equals(state)) throw new IllegalStateException("CSV_INSTALL_CONFIGURATION");
    // A stopped delivery is looked up again as soon as it is valid.
    if(!"ACK".equals(state)) throw pending();
  }


  private record Observation(String role,ObjectNode installed,ObjectNode head) {}

  private Observation observe(String role,String source,ObjectNode p,JsonNode proofs,JsonNode request) {
    var installed=transport.csvCall(tenant,source,role,"UDP","INSTALLED",RowCsvGrant.installedQuery(p,proofs),()->true);
    verifyJob(installed,p,proofs.at("/1/attestationRef"),CodelistProfiles.selected(p));
    var head=transport.csvCall(tenant,source,role,"UDP","HEAD",RowCsvGrant.headQuery(request.get("lot")),()->true);
    validateBase(head);
    RowRetry.same(request.get("base").equals(head) || RowCsvGrant.sameLot(request.required("lot"),head),"CSV_HEAD");
    return new Observation(role,installed,head);
  }

  private void authorize(PrincipalContext actor,String source,String capability) {
    if(transport==null
        || !actor.tenantId().equals(tenant) || actor.actorType()!=PrincipalContext.ActorType.SERVICE
        || !actor.scopes().equals(Set.of(capability)) || source==null || source.isBlank()) throw new SecurityException();
    registry.requireExecution(actor,source,capability);
  }

  private Optional<Map<String,Object>> find(String source,String digest) {
    return db.sql("""
        select %s,d.consent_until from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
        join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id and d.decision='APPROVE'
        where p.tenant_id=:t and p.source_id=:s and x.scope_hash=:h
        """.formatted(RowCsvFrozen.COLUMNS)).param("t",tenant).param("s",source).param("h",digest).query().listOfRows().stream().findFirst();
  }

  boolean owns(String source,String digest) {
    return db.sql("""
        select exists(select from ouf_onboarding.csv_execution x join ouf_onboarding.csv_practice p using(practice_id)
          join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id and d.decision='APPROVE'
          where p.tenant_id=:t and p.source_id=:s and x.scope_hash=:h)
        """).param("t",tenant).param("s",source).param("h",digest).query(Boolean.class).single();
  }

  Optional<ObjectNode> answer(PrincipalContext actor,String source,String digest,String role) {
    if(!tenant.equals(actor.tenantId()) || !digest.matches("[a-f0-9]{64}")) throw new SecurityException();
    var found=find(source,digest);
    if(found.isEmpty()) return Optional.empty();
    var row=found.get();
    authorize(actor,source,"ouf."+role.toLowerCase(Locale.ROOT)+".ingestion-decision.read");
    var stored=doc(row,"pair");
    if(stored==null) {
      requireActive(source);
      if(row.get("incident")==null && closure((UUID)row.get("practice_id"))==null
          && RowCsvFlow.permission((String)row.get("phase"),RowCsvFlow.Operation.RECONCILE)==RowCsvFlow.Gate.WAIT)
        throw pending();
      throw new SecurityException();
    }
    ObjectNode grant=stored.required("grant").deepCopy();
    try {
      verify(source,row,doc(row,"request_body"),List.of(role),actor);
      if(row.get("technical")!=null) {
        var current=find(source,digest).orElseThrow(SecurityException::new);
        if(closure((UUID)current.get("practice_id"))!=null) throw new SecurityException();
        if(current.get("reissue")!=null || current.get("incident")!=null
            || !Objects.equals(row.get("proof_generation"),current.get("proof_generation"))) throw pending();
        var consent=(java.sql.Timestamp)current.get("consent_until");
        return Optional.of(RowIngestionDecision.renewed(grant,role,validity(current),
            consent==null?null:consent.toInstant(),Instant.now()));
      }
      return Optional.of(RowIngestionDecision.response(grant,role,true));
    } catch(SecurityException denied) {
      authorize(actor,source,"ouf."+role.toLowerCase(Locale.ROOT)+".ingestion-decision.read");
      return Optional.of(RowIngestionDecision.response(grant,role,false));
    }
  }

  ObjectNode issue(PrincipalContext actor,String source,ObjectNode request) {
    RowCsvGrant.validate(request);
    authorize(actor,source,"ouf.onboarding.lot-grant.request");
    String digest=hash(request.at("/lot/scope")).substring(7);
    var row=find(source,digest).orElseThrow(SecurityException::new);
    if(!row.get("publication_id").toString().equals(text(request,"publicationId"))) throw new SecurityException();
    if("INSTALLING".equals(row.get("phase")) && row.get("incident")==null && row.get("reissue")==null) {
      awaitInstallation((UUID)row.get("practice_id"));
      row=find(source,digest).orElseThrow(SecurityException::new); // Everything is verified on what is true now.
    }
    return verify(source,row,request,List.of("ONBOARDING","AUTHORIZATION"),actor);
  }

  private void requireActive(String source) {
    if(db.sql("""
        select not exists(select from ouf_onboarding.source where source_id=:s and status<>'DISABLED')
          or exists(select from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=:s and closes)
          or exists(select from ouf_onboarding.row_control_event where tenant_id=:t and source_id=:s and not allowed)
          or ouf_onboarding.row_withdrawal_head(:t,:s) is distinct from 0
        """).param("s",source).param("t",tenant).query(Boolean.class).single()) throw new SecurityException();
  }

  private static void admission(Map<String,Object> row) {
    if(!RowCsvFlow.admits((String)row.get("phase"),row.get("pair")!=null,row.get("receipt_id")!=null))
      throw new SecurityException();
  }

  // Check again under the execution lock. An earlier HEAD read can overlap the
  // receipt or another observer. Never recreate a grant from an advanced head.
  static ObjectNode reconcileHead(ObjectNode request,boolean issued,ObjectNode pinned,ObjectNode outcome,
                                  List<ObjectNode> heads) {
    for(var head:heads) {
      validateBase(head);
      if(request.required("base").equals(head)) {
        if(pinned!=null) throw pending(); // A newer observation committed while this read was in flight.
        continue;
      }
      if(!issued || !RowCsvGrant.sameLot(request.required("lot"),head)
          || pinned!=null && !pinned.equals(head)
          || outcome!=null && !RowCsvGrant.promoted(outcome,head)) throw new SecurityException();
      pinned=head;
    }
    return pinned;
  }

  // Only a recorded refusal is a negative vote. A permission or a service missing now is a wait,
  // so the consumer neither proceeds nor gives up.
  private ObjectNode verify(String source,Map<String,Object> row,ObjectNode request,List<String> roles,PrincipalContext actor) {
    var practice=(UUID)row.get("practice_id");
    tx.executeWithoutResult(status->{
      lock(source);
      authorize(actor,source,requestCapability(roles));
      supersede(practice);
    });
    if(closure(practice)!=null) throw new SecurityException();
    if(row.get("reissue")!=null || Set.of("PUBLISHED","INSTALLING","INSTALLED","EXECUTING","PROMOTING").contains(row.get("phase"))
        && expired(row)) throw pending();
    try { return observeAll(source,row,request,roles,null,actor); }
    catch(RowRetry.Definitive conflict) {
      boolean refused=CodelistProfiles.joint(doc(row,"facts"))
          && Set.of("SOURCE_REQUEST_REJECTED","CSV_INCOMPATIBLE").contains(conflict.getMessage());
      tx.executeWithoutResult(status->{
        lock(source);
        authorize(actor,source,requestCapability(roles));
        String installation=installIncident(conflict.getMessage());
        if("INSTALLED".equals(row.get("phase")) && (installation!=null ||
            Set.of(TOO_LARGE,"SOURCE_REQUEST_REJECTED","SOURCE_REQUEST_INVALID").contains(conflict.getMessage())))
          stopInstallation(row,installation!=null?installation:TOO_LARGE.equals(conflict.getMessage())?TOO_LARGE:"INVALID",null);
        else veto(practice,refused?"CSV_INCOMPATIBLE":"INVALID");
      });
      throw new SecurityException();
    } catch(IllegalArgumentException unusable) {
      if (!CodelistProfiles.joint(doc(row,"facts"))) throw unusable;
      throw pending(60);
    } catch(SecurityException denied) {
      authorize(actor,source,requestCapability(roles));
      var until=validity(row);
      requireActive(source);
      if(closure(practice)!=null || !until.isAfter(Instant.now())) throw denied;
      throw pending(60);
    }
  }

  private static String requestCapability(List<String> roles) {
    return roles.size()==2?"ouf.onboarding.lot-grant.request":
        "ouf."+roles.getFirst().toLowerCase(Locale.ROOT)+".ingestion-decision.read";
  }

  private ObjectNode observeAll(String source,Map<String,Object> row,ObjectNode request,List<String> roles,Work renewal,
                                PrincipalContext actor) {
    ObjectNode p=doc(row,"facts");
    var approved=RowCsvFrozen.view(db,readings,row);
    verified(approved,p);
    var check=approved.document();
    String ref=text(p.get("scope"),"bundleRef");
    require(tenant.equals(p.at("/scope/tenant").asText()) && source.equals(p.at("/scope/sourceId").asText())
        && p.get("scope").equals(request.at("/lot/scope")),"CSV_BINDING");
    if(!transport.csvProfile(tenant,source).accepts(row.get("routes_binding"))) throw new SecurityException();
    if(row.get("incident")!=null || !instant(p,"expiresAt").isAfter(Instant.now())
        || renewal==null && row.get("pair")!=null && !validity(row).isAfter(Instant.now()))
      throw new SecurityException();
    if(row.get("request_body")!=null && !canonical(request).equals(row.get("request_body")))
      throw new DomainFailure(HttpStatus.CONFLICT,"CSV_CONFLICT","È già stato richiesto un altro caricamento.");
    requireActive(source);
    if(!"INSTALLED".equals(row.get("phase")))
      RowCsvFlow.requirePermission((String)row.get("phase"),RowCsvFlow.Operation.RECONCILE);
    admission(row);
    var practiceId=(UUID)row.get("practice_id");
    practice.approved(tenant,practiceId,source,false);
    acknowledged(p);
    var proofs=doc(row,"proofs").required("items");
    RowGateway.verify(proofs,check.required("mapping"));
    var observations=new ArrayList<Observation>();
    try {
      for(String role:roles) observations.add(observe(role,source,p,proofs,request));
    } catch(SourceApiFetchPort.Failure failure) {
      if(RowRetry.closes(failure)) throw new RowRetry.Definitive(RowRetry.tooLarge(failure)?TOO_LARGE:failure.code());
      String cause=RowRetry.reason(failure);
      if(renewal!=null && RowRetry.administrative(cause)) throw failure;
      // Ingestion drives this retry. Report the last answer without inventing a local retry time.
      if(renewal==null && "INSTALLED".equals(row.get("phase")) && !cause.equals(row.get("waiting_reason"))) db.sql("""
          update ouf_onboarding.csv_execution set waiting_reason=:reason,waiting_since=clock_timestamp()
          where practice_id=:p and phase='INSTALLED' and incident is null and fence is null and reissue is null
            and proof_generation=:generation and routes_binding=:binding
          """).param("reason",cause).param("p",practiceId)
          .param("generation",row.get("proof_generation")).param("binding",row.get("routes_binding")).update();
      throw pending(failure.transientFailure()?failure.callerWait():5);
    } catch(IllegalArgumentException unusable) {
      throw pending(60);
    }
    var ingestion=registry.csvRoleRead(tenant,source,ref,MappingReader.INGESTION_RUNTIME);
    var resolver=registry.csvRoleRead(tenant,source,ref,MappingReader.UDP);
    var pair=tx.execute(status->{
      lock(source);
      if(renewal==null) authorize(actor,source,requestCapability(roles));
      practice.approved(tenant,practiceId,source,true);
      authorizeCurrent(source,row);
      if(!instant(p,"expiresAt").isAfter(Instant.now())) throw new SecurityException();
      if(!transport.csvProfile(tenant,source).accepts(row.get("routes_binding"))) throw new SecurityException();
      var stored=db.sql("""
          select %s,o.artifact from ouf_onboarding.csv_execution x
          left join ouf_onboarding.row_lot_outcome o on o.receipt_id=x.receipt_id
          where x.practice_id=:p and x.incident is null
            and not exists(select from ouf_onboarding.row_lot_conflict where lot_key=o.lot_key)
          for update of x
          """.formatted(RowCsvFrozen.COLUMNS)).param("p",row.get("practice_id")).query().listOfRows();
      if(stored.size()!=1) throw new SecurityException();
      var current=stored.getFirst();
      admission(current);
      if(!Objects.equals(current.get("reissue"),row.get("reissue")) ||
          !Objects.equals(current.get("proof_generation"),row.get("proof_generation"))) throw pending();
      if(renewal!=null) require(current(renewal),"CSV_FENCE");
      if(!Objects.equals(current.get("routes_binding"),row.get("routes_binding"))
          || !Objects.equals(current.get("facts"),row.get("facts"))
          || !Objects.equals(current.get("proofs"),row.get("proofs"))) throw new SecurityException();
      // Stored again in the meantime. The next attempt reads that text and verifies it.
      if(!RowCsvFrozen.key(current).equals(RowCsvFrozen.key(row))) throw pending();
      if(current.get("pair")!=null && !canonical(request).equals(current.get("request_body")))
        throw new DomainFailure(HttpStatus.CONFLICT,"CSV_CONFLICT","È già stato richiesto un altro caricamento.");
      requireActive(source);
      var active=registry.active().orElseThrow(SecurityException::new);
      var policyBundle=registry.load(active.bundleId(),active.version());
      record Decision(Instant until,boolean acknowledged) {}
      var decisions=db.sql("""
          select fresh_until,exists(select from ouf_onboarding.row_control_delivery d
              where d.event_id=e.event_id and d.recipient='UDP' and d.state='ACK')
          from ouf_onboarding.row_live_decision e where e.bundle_ref=:r and not e.renewal and
            (operation='PUBLISH' or stream=ouf_onboarding.row_read_stream(bundle_ref,'INGESTION_RUNTIME')
              or stream=ouf_onboarding.row_read_stream(bundle_ref,'UDP'))
          """).param("r",ref).query((r,i)->
              new Decision(r.getTimestamp(1).toInstant(),r.getBoolean(2))).list();
      if(decisions.size()!=3) throw new SecurityException();
      if(!decisions.stream().allMatch(Decision::acknowledged)) throw pending();
      var until=Collections.min(List.of(Collections.min(decisions.stream().map(Decision::until).toList()),
          instant(p,"expiresAt"),instant(proofs.get(1),"expiresAt")));
      if(renewal==null && current.get("pair")!=null) {
        var frozen=validity(current);
        if(frozen.isAfter(until) || !frozen.isAfter(Instant.now())) throw new SecurityException();
        until=frozen;
      }
      if(registry.refused(ingestion,registry.periodicReader(tenant,source,ref,MappingReader.INGESTION_RUNTIME,until),tenant,source,ref,until,policyBundle)
          || registry.refused(resolver,registry.periodicReader(tenant,source,ref,MappingReader.UDP,until),tenant,source,ref,until,policyBundle))
        return null;
      var history=db.sql("""
          select e.*,l.event_id is not null and
            (select count(*)=2 from ouf_onboarding.row_control_delivery d where d.event_id=e.event_id and d.state='ACK') live
          from ouf_onboarding.row_control_event e left join ouf_onboarding.row_live_decision l using(event_id)
          join ouf_onboarding.row_control_delivery ack on ack.event_id=e.event_id
            and ack.recipient='INGESTION_RUNTIME' and ack.state='ACK'
          where e.bundle_ref=:ref and not e.renewal and (e.operation='PUBLISH' or
            e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,'INGESTION_RUNTIME'))
          order by e.sequence
          """).param("ref",ref)
          .query((r,n)->new RowPeriodicControl.Event(RowDelivery.control(r),r.getBoolean("live"))).list();
      var o=new ArrayList<RowPeriodicControl.Event>();
      var a=new ArrayList<RowPeriodicControl.Event>();
      for(var e:history) {
        if(!e.wire().path("allowed").booleanValue()) throw new SecurityException();
        ("ONBOARDING".equals(text(e.wire(),"producer"))?o:a).add(e);
      }
      if(o.isEmpty() || a.isEmpty() || !o.getLast().live() || !a.getLast().live()) throw pending();
      var facts=p.deepCopy().put("expiresAt",until.toString());
      var saved=current.get("pair")==null?null:renewal==null && current.get("technical")!=null
          ?doc(current,"technical").required("events"):doc(current,"pair").at("/grant/events");
      var events=RowPeriodicControl.csvEvents(facts,check.required("mapping"),
          new RowPeriodicControl.History(0L,false,o,a),Instant.now(),saved);
      var result=renewal==null && current.get("technical")==null?RowCsvGrant.pair(p,request,approved,proofs,events,until,Instant.now())
          :doc(current,"pair");
      if(current.get("pair")!=null) {
        if(!canonical(result).equals(current.get("pair"))) throw new SecurityException();
        RowCsvGrant.verifyOriginal(result,p,request,approved,events);
        if(renewal==null) {
          var technical=doc(current,"technical");
          if(!canonical(events).equals(canonical(technical==null?result.at("/grant/events"):technical.required("events")))
              || technical!=null && !hash(result.required("grant")).equals(text(technical,"grantHash")))
            throw new SecurityException();
        }
      }
      if(canonical(result).getBytes(StandardCharsets.UTF_8).length>1048576)
        throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,"ROW_SIZE","Limite della risposta superato");
      ObjectNode pinned;
      try {
        pinned=reconcileHead(request,current.get("pair")!=null,
            doc(current,current.get("visible_head")==null?"observed_head":"visible_head"),
            doc(current,"artifact"),observations.stream().map(Observation::head).toList());
      } catch(SecurityException conflict) { throw new RowRetry.Definitive("CSV_HEAD"); }
      if(renewal==null && current.get("pair")!=null) {
        if(pinned!=null && current.get("observed_head")==null)
          db.sql("update ouf_onboarding.csv_execution set observed_head=:h where practice_id=:p")
              .param("p",practiceId).param("h",canonical(pinned)).update();
        return doc(current,"pair");
      }
      if(renewal!=null) {
        if(pinned!=null) {
          require(current.get("artifact")!=null,"CSV_HEAD");
          promote(renewal,",reissue=null",pinned);
          return doc(current,"pair");
        }
        recordAssents(row,observations,result);
        var technical=JSON.createObjectNode().put("expiresAt",until.toString()).put("grantHash",hash(result.required("grant")));
        technical.set("events",events);
        advance(renewal,null,",technical=:technical",Map.of("technical",canonical(technical)));
        return result;
      }
      require("INSTALLED".equals(current.get("phase")) && observations.size()==2,"CSV_ASSENT");
      String run=text(request.get("lot"),"ingestionRunId");
      db.sql("select pg_advisory_xact_lock(hashtextextended(:run,125))").param("run",run).query().singleRow();
      if(db.sql("select exists(select from ouf_onboarding.csv_execution where ingestion_run_id=:run)")
          .param("run",uuid(run)).query(Boolean.class).single())
        throw new DomainFailure(HttpStatus.CONFLICT,"CSV_CONFLICT","Esecuzione già associata a un lotto.");
      recordAssents(row,observations,result);
      require(db.sql("""
          update ouf_onboarding.csv_execution set pair=:pair,request_body=:body,phase=:next,waiting_reason=null
          where practice_id=:p and phase=:expected and pair is null and clock_timestamp()<:until
          """).param("expected",RowCsvFlow.GRANT.from).param("next",RowCsvFlow.GRANT.to)
          .param("p",row.get("practice_id")).param("pair",canonical(result)).param("body",canonical(request))
          .param("until",java.sql.Timestamp.from(until)).update()==1,"CSV_GRANT");
      return result;
    });
    // The permission is missing now. Only a recorded refusal closes the run.
    if(pair==null) throw new SecurityException();
    return pair;
  }

  private void recordAssents(Map<String,Object> row,List<Observation> observations,ObjectNode result) {
      for(var proof:observations) {
        var answer=RowIngestionDecision.response((ObjectNode)result.get("grant"),proof.role,true);
        db.sql("""
            insert into ouf_onboarding.csv_assent(practice_id,proof_generation,producer,installed,partition_head,decision)
            values(:p,:generation,:role,:installed,:head,:answer)
            """).param("p",row.get("practice_id")).param("generation",row.get("proof_generation")).param("role",proof.role).param("installed",canonical(proof.installed))
            .param("head",canonical(proof.head)).param("answer",canonical(answer)).update();
      }
  }

  private void authorizeCurrent(String source,Map<String,Object> row) {
    if(!db.sql("""
        select exists(select from ouf_onboarding.csv_execution x
          join ouf_onboarding.published_configuration p on p.publication_id=x.publication_id
            and (p.active or ouf_onboarding.csv_preparing(p.publication_id))
          join ouf_onboarding.approval_challenge c on c.challenge_id=x.challenge_id and c.status='CONFIRMED'
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id and v.state='ACTIVE'
          where x.practice_id=:p and p.source_id=:s and p.onboarding_version_id=x.practice_id
            and c.configuration_hash=v.configuration_hash and x.incident is null
            and exists(select from ouf_onboarding.approval_decision d where d.challenge_id=x.challenge_id
              and d.decision='APPROVE' and (d.consent_until is null or d.consent_until>clock_timestamp())))
        """).param("p",row.get("practice_id")).param("s",source)
        .query(Boolean.class).single()) throw new SecurityException();
  }

  private void veto(UUID practice,String reason) {
    db.sql("update ouf_onboarding.csv_execution set incident=:reason where practice_id=:p and incident is null")
        .param("reason",reason).param("p",practice).update();
  }

  RowExchange.RejectedOutcome rejectOutcome(JsonNode lot,String code) {
    // Access already matched the authenticated run. Fence a concurrent receipt or reissue.
    int changed=db.sql("""
        update ouf_onboarding.csv_execution x set incident=:code,fence=null,lease_until=null
        from ouf_onboarding.csv_practice p where p.practice_id=x.practice_id and p.tenant_id=:t
          and p.source_id=:s and x.phase='EXECUTING' and x.receipt_id is null and x.incident is null
          and x.reissue is null and x.pair::jsonb#>'{command,lot}'=cast(:lot as jsonb)
        """).param("code",code).param("t",tenant).param("s",lot.at("/scope/sourceId").asText())
        .param("lot",canonical(lot)).update();
    if(changed==0 && find(lot.at("/scope/sourceId").asText(),hash(lot.get("scope")).substring(7))
        .filter(row->row.get("reissue")!=null).isPresent()) throw pending();
    return new RowExchange.RejectedOutcome(code);
  }

  UUID checkOutcome(ObjectNode event) {
    var lot=event.required("lot");
    var row=find(lot.at("/scope/sourceId").asText(),hash(lot.get("scope")).substring(7));
    if(row.isEmpty()) return null;
    var state=row.get();
    var pair=doc(state,"pair");
    practice.approved(tenant,(UUID)state.get("practice_id"),lot.at("/scope/sourceId").asText(),true);
    if(state.get("reissue")!=null || !validity(state).isAfter(Instant.now())) throw pending();
    if(pair==null || !lot.equals(pair.at("/command/lot"))) throw new SecurityException();
    boolean complete="COMPLETE".equals(text(event,"status"));
    long count=counter(event,"rows",0);
    int expected=RowCsvFrozen.view(db,readings,state).rows();
    if(count>expected || complete && count!=expected) throw rejectOutcome(lot,"OUTCOME_ROWS");
    return (UUID)state.get("practice_id");
  }

  void outcome(UUID execution,ObjectNode event,UUID receipt) {
    var edge="COMPLETE".equals(text(event,"status"))?RowCsvFlow.COMPLETE:RowCsvFlow.BLOCK;
    // Serialize receipt vs early promotion, retaining both facts on disagreement.
    var observed=db.sql("select observed_head,reissue from ouf_onboarding.csv_execution where practice_id=:p for update")
        .param("p",execution).query().singleRow();
    if(observed.get("reissue")!=null) throw pending();
    var early=doc(observed,"observed_head");
    boolean conflict=early!=null && !RowCsvGrant.promoted(event,early);
    require(db.sql("""
        update ouf_onboarding.csv_execution set phase=:phase,receipt_id=:r,next_at=clock_timestamp(),
            incident=case when :conflict then 'CSV_HEAD' else incident end
        where practice_id=:p and phase=:expected and incident is null and receipt_id is null
        """).param("conflict",conflict).param("r",receipt).param("phase",edge.to).param("expected",edge.from)
        .param("p",execution).update()==1,"CSV_OUTCOME");
  }
}
