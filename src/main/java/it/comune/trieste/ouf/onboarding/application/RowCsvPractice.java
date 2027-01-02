package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowModelArchive.*;
import static it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** One immutable selection. The native lock version fences every transition.
 * No object-store or Semantic call is made inside a transaction. */
@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
public class RowCsvPractice {
  public static final String PIN="ouf.onboarding.row-model.pin.read";
  public static final String EVIDENCE=RowFileReview.EVIDENCE;
  private static final String CREATE="ouf.managed-source.onboarding.create";
  @org.springframework.beans.factory.annotation.Autowired private RowCsvExecution execution;
  @org.springframework.beans.factory.annotation.Autowired private RowCsvReadings readings=RowCsvReadings.none();
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final SourceColumnIdentity columns;
  private final ManagedFileService files;
  private final OnboardingService onboarding;
  private final RowSemantic semantic;
  private final SourceApiRecovery recovery;
  @Value("${ouf.onboarding.row-model.workload-tenant:}") private String workloadTenant;
  private final java.util.concurrent.atomic.AtomicBoolean busy=new java.util.concurrent.atomic.AtomicBoolean();
  // Bound foreground dispatches to Semantic independently of the durable recovery worker.
  private final Semaphore immediateAssessments=new Semaphore(4);
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RowCsvPractice.class);
  private final RowModelArchive archive;
  private final AuthorizationPolicyRegistry grants;
  private final ObjectProvider<ManagedFileStagingStore> storage;
  @Value("${ouf.onboarding.row-model.semantic-client:}") private String verifier;
  @Value("${ouf.authorization.analysis-mandate.mcp-workload:}") private String mcp;
  @org.springframework.beans.factory.annotation.Autowired private CsvLimits limits=CsvLimits.DEFAULT;
  // What the lot accepts downstream today. Not part of the practice policy: a larger lot must free the open cards.
  @Value("${ouf.onboarding.row-model.csv-lot-max-elements:10000}") private long lotMaxElements=10_000;
  // How Ingestion delivers to UDP: in groups, or one element at a time. The two sizes in bytes belong to the second.
  @Value("${ouf.onboarding.row-model.csv-lot-bulk-enabled:false}") private boolean lotBulk;
  @Value("${ouf.onboarding.row-model.csv-lot-max-state-bytes:33554432}") private long lotMaxStateBytes=33_554_432;
  @Value("${ouf.onboarding.row-model.csv-lot-max-delivery-bytes:67108864}") private long lotMaxDeliveryBytes=67_108_864;
  @Value("${ouf.onboarding.row-model.csv-page-rows:8192}") private int pageRows;
  @Value("${ouf.onboarding.row-model.csv-page-bytes:2097152}") private int pageBytes;
  @Value("${ouf.onboarding.row-model.csv-local-key-enabled:false}") private boolean localKey;
  @Value("${ouf.onboarding.row-model.csv-row-number-enabled:false}") private boolean rowNumbers;
  @Value("${ouf.onboarding.row-model.csv-reader-proofs-v1:false}") private boolean readerProofs;

  @Value("${ouf.onboarding.row-model.csv-partial-min-readable-per-mille:950}") private int partialPerMille;
  @Value("${ouf.onboarding.row-model.csv-partial-min-values:20}") private int partialValues;

  boolean typedEnabled() { return readerProofs; }

  /** The current threshold serves only the openings: every practice keeps its own. */
  private RowCsvReaderProofs.PartialRule openingRule(String contract) {
    if (!RowCsvReaderProofs.contract(contract).partial()) return null;
    if (!RowCsvReaderProofs.PartialRule.allowed(partialPerMille,partialValues))
      throw SourceApiService.failure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ROW_COMPATIBILITY",false);
    return new RowCsvReaderProofs.PartialRule(partialPerMille,partialValues);
  }

  private RowCsvCapacity.Limits lotLimits() {
    return lotBulk?RowCsvCapacity.Limits.bulk(lotMaxElements)
        :new RowCsvCapacity.Limits(lotMaxElements,lotMaxStateBytes,lotMaxDeliveryBytes);
  }

  /** Present only when a file may be the new version of a published list. */
  @org.springframework.beans.factory.annotation.Autowired(required=false) private CsvVersions versions;

  /** The published lists that this person may update. Empty when the choice is off. */
  public Optional<JsonNode> destinations(PrincipalContext actor) {
    return versions==null?Optional.empty():Optional.of(versions.destinations(actor));
  }

  private static CsvVersions.Owner owner(Head h) { return new CsvVersions.Owner(h.tenant(),h.issuer(),h.subject()); }

  /** The comparison of a revision that has passed its checks, or null for a practice opened without a list to choose. */
  CsvVersions.Version version(UUID id,JsonNode model,JsonNode opening) {
    if (opening==null) return null;
    if (versions==null) throw SourceApiService.failure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ROW_COMPATIBILITY",false);
    return model==null?null:versions.version(id,model.required("revision").intValue()).orElse(null);
  }

  /** What replaces the published version, and the columns that everybody will read, are part of what the person approves. */
  void bindVersion(ObjectNode config,UUID id,JsonNode model,JsonNode opening) {
    var version=version(id,model,opening);
    if (version==null) return;
    config.set("version",version.pin());
    var columns=new TreeSet<String>();
    for (var leaf:model.at("/plan/leaves"))
      if (RowV2.openable(leaf) && "OPEN".equals(leaf.path("dataAccessLabel").asText())) columns.add(leaf.at("/target/propertyIri").asText());
    config.set("open",VisibilityWire.open(columns,Set.of()));
  }

  void promoted(UUID id) {
    if (versions!=null) db.sql("select max(revision) from ouf_onboarding.csv_comparison where practice_id=:p").param("p",id)
        .query(Integer.class).optional().ifPresent(revision->versions.promoted(id,revision));
  }

  /** Null when the differences are ready for the card. */
  private Map<String,Object> comparing(Head h) {
    Optional<ObjectNode> state;
    try {
      state=versions.compare(owner(h),h.id(),h.opening(),h.model(),()->storage.getObject().get(h.staging()),h.choices());
    } catch (DomainFailure | IllegalArgumentException failure) {
      String message=CsvVersions.refused(failure);
      if(CsvVersions.replaces(h.opening()) && ("CSV_RENAME".equals(failure.getMessage())
          || failure instanceof DomainFailure d && "CSV_RENAME".equals(d.code()))) {
        var waiting=new LinkedHashMap<>(progress(h));
        waiting.put("reviewUrl",comparisonUrl(h,true));
        waiting.put("message","Conferma nella pagina privata quali colonne hanno cambiato nome.");
        waiting.put("next",SourceApiNext.blocked("CSV_RENAME","HUMAN",List.of(),(String)waiting.get("message")));
        return waiting;
      }
      if (message==null) throw failure;
      return tx.execute(status->{
        var current=lock(h);
        return current.version()!=h.version() || current.phase()!=Phase.PASS?progress(current):correct(current,message);
      });
    }
    if (state.filter(s->"READY".equals(s.path("state").asText())).isPresent()) return null;
    var out=progress(head(h.tenant(),h.id(),false));
    if (state.isPresent()) return out;
    // The published version is asked for its generation first. The next look starts the comparison.
    out=new LinkedHashMap<>(out);
    comparison(h,out,JSON.createObjectNode().put("state","PENDING"));
    return out;
  }

  /** What the caller does while UDP compares the file with the published list. */
  private void comparison(Head h,Map<String,Object> out,JsonNode state) {
    String ended=state==null?null:CsvVersions.ended(state);
    if (ended!=null) {
      out.put("state","HELD");
      out.put("message",ended);
      out.put("next",SourceApiNext.blocked("CSV_COMPARISON_ENDED","OPERATOR",List.of(),ended));
    } else if (state==null || "READY".equals(state.path("state").asText())) {
      if (h.phase()==Phase.PASS) out.put("next",prepareStep(h.id(),h.sourceId(),h.batch(),h.unit(),h.version(),"compare",
          "Confronta il file con l’elenco e prepara la scheda."));
    } else {
      boolean waits=Set.of("WAITING","EXHAUSTED").contains(state.path("state").asText());
      if(waits) out.put("reviewUrl",comparisonUrl(h,false));
      String message=waits?"Un servizio è temporaneamente indisponibile. Il confronto riprenderà automaticamente."
          :"Sto confrontando il file con i dati pubblicati.";
      var next=SourceApiNext.step("POLL",waits?"CSV_SERVICE_WAIT":"CSV_VERIFYING",message);
      next.put("tool","source.onboarding.read");
      next.put("arguments",Map.of("sourceId",h.sourceId(),"onboardingVersionId",h.id().toString()));
      next.put("terminalStates",List.of("VERIFIED","BLOCKED","STALE"));
      next.put("pollAfterSeconds",waits?60:5);
      next.put("deadline",Instant.now().plusSeconds(waits?3600:900).toString());
      out.put("message",message);
      out.put("next",next);
    }
  }

  @jakarta.annotation.PostConstruct void checkLotLimits() { lotLimits(); }

  public static String readerInstruction(String code) {
    return switch (code) {
      case RowCsvReaderProofs.INVALID -> "Le prove di lettura non hanno il formato o i conteggi previsti. Verifica la versione del contratto.";
      case RowCsvReaderProofs.MISMATCH -> "Il profilo della tabella o le prove di lettura non corrispondono alla pratica. Rileggi la pratica e verifica le colonne.";
      case RowCsvReaderProofs.BINDING -> "La lettura proposta non corrisponde alla colonna, al tipo o alla copertura verificata. Ricontrolla la proposta.";
      case RowCsvReaderProofs.IDENTITY -> "La colonna che identifica le righe deve conservare il testo originale.";
      case RowCsvReaderProofs.ZERO -> "La lettura come numero eliminerebbe gli zeri iniziali. Conserva il testo.";
      case RowCsvReaderProofs.LIMIT -> "La tabella o i numeri superano i limiti della lettura proposta.";
      default -> "La lettura richiesta non è abilitata per questa pratica. Verifica la versione del contratto.";
    };
  }

  public static boolean readerError(String code) {
    return code!=null && RowCsvReaderProofs.ERRORS.contains(code);
  }

  /** Null means no reader proof and no vocabulary profile. */
  private String practicePolicy(String readers,String profile) {
    var policy=policyDigest();
    if (readers!=null) policy=hash(JSON.createArrayNode().add(policy).add(readers));
    return profile==null?policy:hash(JSON.createArrayNode().add(policy).add(profile));
  }
  private static final String NONE="none";
  /** The expected digest by profile and by the contract saved with the practice: every version stays readable. */
  private ObjectNode policies() {
    var out=JSON.createObjectNode();
    for (String profile:List.of(NONE,CodelistProfiles.V2,CodelistProfiles.V3)) {
      var by=out.putObject(profile);
      by.put(NONE,practicePolicy(null,NONE.equals(profile)?null:profile));
      for (String contract:RowCsvReaderProofs.contracts())
        by.put(contract,practicePolicy(contract,NONE.equals(profile)?null:profile));
    }
    return out;
  }
  @Value("${ouf.onboarding.row-model.links-choice:false}") private boolean linksChoice;
  boolean linksEnabled() { return linksChoice && columnAccess; }
  boolean localKeyEnabled() { return localKey && columnAccess; }
  /** Whether new plans may leave the rows without a key. */
  private boolean rowNumbersEnabled(Head h) { return rowNumbers && columnAccess && h.eligible(); }
  /** Switching off stops new plans only: a practice that has already had its card takes answers and goes on. */
  private void requireKeys(Head h,JsonNode basis) {
    if (!RowCsvNumbers.keyless(basis) || rowNumbersEnabled(h)) return;
    require(db.sql("""
        select exists(select from ouf_onboarding.csv_row_outcome where practice_id=:p and counts::jsonb->'rowNumbers' is not null)
        """).param("p",h.id()).query(Boolean.class).single(),"RECORD_KEY");
  }
  @Value("${ouf.onboarding.row-model.csv-column-access-v1:false}") private boolean columnAccess;
  @Value("${ouf.onboarding.csv-meaning-review-enabled:false}") private boolean meaningEnabled;
  @Value("${ouf.onboarding.row-model.discovery-v2-enabled:false}") private boolean discoveryOffersEnabled;
  private final CsvMeaningHistory meanings;
  @Value("${ouf.onboarding.row-model.csv-schema-version:}") private String schema;
  @Value("${ouf.onboarding.row-model.csv-policy-version:}") private String policy;
  @Value("${ouf.onboarding.row-model.csv-environment:}") private String environment;
  @Value("${ouf.onboarding.row-model.csv-eligible-from:}") private String since;
  @Value("${ouf.onboarding.row-model.ingestion-readers:}") private List<String> ingestion;
  @Value("${ouf.onboarding.row-model.udp-readers:}") private List<String> udp;
  @Value(ReviewCardLifetime.PROPERTY) private Duration ttl;
  @Value("${ouf.authorization.ths.public-origin:}") private String origin;
  @Value("${ouf.onboarding.published-data.enabled:false}") private boolean publishedData;
  @Value("${ouf.onboarding.row-model.visibility-enabled:false}") private boolean visibilityEnabled;

  RowCsvPractice(JdbcClient db,TransactionTemplate tx,ManagedFileService files,OnboardingService onboarding,
                 RowSemantic semantic,RowModelArchive archive,AuthorizationPolicyRegistry grants,SourceApiRecovery recovery,
                 ObjectProvider<ManagedFileStagingStore> storage) {
    this.db=db;
    this.meanings=new CsvMeaningHistory(db);
    this.tx=tx;
    this.columns=new SourceColumnIdentity(db,tx);
    this.files=files;
    this.onboarding=onboarding;
    this.semantic=semantic;
    this.recovery=recovery;
    this.archive=archive;
    this.grants=grants;
    this.storage=storage;
  }

  enum Phase {
    DRAFT, VERIFYING, PASS, BLOCKED, IN_REVIEW, CHANGES_REQUESTED, REJECTED, APPROVED, STALE, CURRENT;
    void check(Phase next) {
      boolean legal=switch (this) {
        case DRAFT, BLOCKED, STALE, CHANGES_REQUESTED -> next==VERIFYING;
        case VERIFYING -> next==PASS || next==BLOCKED;
        case PASS -> next==IN_REVIEW;
        case IN_REVIEW -> next==DRAFT || next==VERIFYING || next==IN_REVIEW || next==CHANGES_REQUESTED || next==REJECTED || next==APPROVED || next==CURRENT;
        case REJECTED, APPROVED, CURRENT -> false;
      };
      if (!legal && !(next==STALE && !closed())) throw stale();
    }
    boolean closed() { return this==REJECTED || this==APPROVED || this==CURRENT; }
    boolean decided() { return closed() || this==CHANGES_REQUESTED; }
    /** The checks have passed and only the person is missing. A published content is held here, without a transition. */
    boolean awaitsPerson() { return this==PASS || this==IN_REVIEW; }
  }

  private String policyDigest() {
    if (pageRows<1 || pageRows>RowCsv.PAGE_ROWS ||
        pageBytes<1 || pageBytes>2097152 ||
        schema.isBlank() || policy.isBlank() || since.isBlank() || !RowV2.CONTRACTS.equals(ingestion)
        || !RowV2.CONTRACTS.equals(udp) || Instant.parse(since).isAfter(Instant.now()))
      throw SourceApiService.failure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ROW_COMPATIBILITY",false);
    // A limit above the default must not change the policy of the practices that are already open or published.
    var base=CsvLimits.DEFAULT;
    return hash(JSON.valueToTree(List.of(schema,policy,environment,since,ingestion,udp,base.maxBytes(),
        Math.min(limits.maxRows(),base.maxRows()),Math.min(limits.maxCells(),base.maxCells()),Math.min(pageRows,512),pageBytes)));
  }

  private static UUID uuid(JsonNode node) {
    UUID id=UUID.fromString(node.asText());
    require(id.toString().equals(node.textValue()),"ROW_ID");
    return id;
  }

  private static ObjectNode document(String text) {
    return text==null?null:parse(text.getBytes(StandardCharsets.UTF_8));
  }

  private void authorize(PrincipalContext actor,String capability,String source,String operation) {
    var resource=source==null?new ResourceContext("capability",null,actor.tenantId(),null,Map.of())
        :new ResourceContext("source",source,actor.tenantId(),null,Map.of("sourceRef",source));
    if (!actor.scopes().contains(capability) || !grants.authorizeActive(actor,resource,capability,operation,Instant.now()).allowed())
      throw new SecurityException();
  }

  private void delegated(PrincipalContext p) {
    if (p.actorType()!=PrincipalContext.ActorType.HUMAN || mcp.isBlank() || !mcp.equals(p.servicePrincipalId()))
      throw new SecurityException();
  }

  private record Head(UUID id,String tenant,String issuer,String subject,UUID asset,String staging,ObjectNode source,
                      ObjectNode pin,ObjectNode selection,int version,Phase phase,int revision,String batch,UUID analysis,
                      ObjectNode basis,String digest,UUID receipt,ObjectNode model,UUID challenge,
                      ObjectNode terms,String challengeStatus,Instant expiresAt,boolean expired,String correction,
                      boolean eligible,ObjectNode warnings,ObjectNode termWait,RowCsvReaderProofs proofs,Integer readerRevision,
                      boolean meaningEnabled,CsvMeaningHistory.Plan meaning,boolean pendingMeaning,boolean withdrawn,
                      RowCsvChoices choices,String rowsHash,ObjectNode opening,int number) {
    String sourceId() { return source.get("sourceId").textValue(); }
    int pinVersion() { return pin==null?0:pin.get("version").intValue(); }
    CodelistPractice.Readers readers() {
      return proofs==null?null:new CodelistPractice.Readers(batch,analysis,readerRevision);
    }
    SourceUnitProfiles.Reference unit() { return SourceUnitProfiles.chatTable(source); }
    /** An automatic check of this proposal opened the current revision: the origin is still the same. */
    boolean continues(int proposal) { return meaning!=null && meaning.origin()==proposal && revision>proposal; }
    /** The code that closed this revision, when the agent can go on from it. */
    String refusal() {
      return phase==Phase.STALE && correction!=null && correction.startsWith("{")
          ?document(correction).path("refusal").textValue():null;
    }
    void owner(PrincipalContext p) {
      if (!subject.equals(p.subjectId()) || !issuer.equals(p.issuer()) || !tenant.equals(p.tenantId())) throw new SecurityException();
    }
  }

  public boolean contains(UUID practice) {
    return db.sql("select exists(select from ouf_onboarding.csv_practice where practice_id=:p)")
        .param("p",practice).query(Boolean.class).single();
  }

  private RowCsvReaderProofs restore(java.sql.ResultSet row) throws java.sql.SQLException {
    if (row.getString("codelist_selection")!=null && row.getString("document")!=null)
      require(hash(document(row.getString("document"))).equals(row.getString("reader_pin_hash")),"CODELIST_PIN");
    if (row.getString("full_document")==null) return null;
    require(typedEnabled(),RowCsvReaderProofs.DISABLED);
    var proofs=RowCsvReaderProofs.project(document(row.getString("source_document")),document(row.getString("full_document")));
    require(hash(proofs.full()).equals(row.getString("full_hash"))
        && proofs.transport().equals(document(row.getString("transport")))
        && proofs.contract().id().equals(row.getString("reader_contract"))
        && hash(proofs.transport()).equals(row.getString("proof_hash")),RowCsvReaderProofs.MISMATCH);
    if (row.getString("document")!=null)
      require(hash(document(row.getString("document"))).equals(row.getString("reader_pin_hash")),RowCsvReaderProofs.MISMATCH);
    return proofs;
  }

  private Head head(String tenant,UUID practice,boolean lock) { return head(tenant,practice,lock,false); }

  /** Only a reading may also see a withdrawn practice: nothing can be done on it any more. */
  private Head head(String tenant,UUID practice,boolean lock,boolean withdrawn) {
    var h=db.sql("""
        select p.*,case when rev.practice_id is null then p.codelist_selection end active_selection,t.version,t.phase,t.revision,t.correction,k.document,b.batch_id,b.analysis_id,
               coalesce(mv.basis,r.basis) basis,r.evidence_hash,r.meaning_offers,r.meaning_basis,r.meaning_origin,r.meaning_references,
               (r.meaning_origin<r.revision and mv.practice_id is null) pending_meaning,
               c.receipt_id,c.model,w.challenge_id,w.term_configuration,q.status challenge_status,q.expires_at,
               r.personal_warnings,q.expires_at<=clock_timestamp() expired,q.csv_term_wait,
               rp.contract reader_contract,rp.full_document,rp.full_hash,rp.transport,rp.proof_hash,k.reader_pin_hash,
               case when t.revision=0 then rp.initial_revision else r.reader_revision end reader_revision,
               (s.status='DISABLED' or v.state='REVOKED' and t.phase<>'APPROVED') withdrawn,
               (select choices from ouf_onboarding.csv_row_choice where practice_id=p.practice_id and revision<=t.revision
                 order by revision desc limit 1) row_choices,o.outcome_hash
          from ouf_onboarding.csv_practice p
          left join ouf_onboarding.csv_reader_proofs rp on rp.practice_id=p.practice_id
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.source_id=p.source_id
          join ouf_onboarding.source s on s.source_id=p.source_id and (:withdrawn or s.status<>'DISABLED')
            and s.owner_ref=p.subject_id and s.source_kind='INTERNAL_MANAGED' and s.acquisition_mode='MANAGED'
            and ouf_onboarding.csv_source_file(p.practice_id,s.metadata)
          join ouf_onboarding.managed_file_asset a on a.asset_id=p.asset_id and (a.status='PROFILED' or :withdrawn and a.status='EXPIRED')
            and a.uploaded_by=p.subject_id and a.staging_ref=p.staging_ref
            and a.content_hash=(cast(p.source_document as jsonb)#>>'{observed,fileHash}')
          join ouf_onboarding.csv_transition t on t.practice_id=p.practice_id and t.version=v.lock_version
          left join ouf_onboarding.csv_pin k on k.practice_id=p.practice_id and k.version=coalesce(t.pin_version,1)
          left join ouf_onboarding.csv_codelist_revocation rev on rev.practice_id=k.practice_id and rev.pin_version<=k.version
          left join ouf_onboarding.row_csv_binding b on b.practice_id=p.practice_id and b.tenant_id=p.tenant_id
            and b.issuer=p.issuer and b.subject_id=p.subject_id
          left join ouf_onboarding.csv_revision r on r.practice_id=p.practice_id and r.revision=t.revision
          left join ouf_onboarding.csv_meaning_verification mv on mv.practice_id=p.practice_id and mv.revision=t.revision
          left join ouf_onboarding.csv_receipt c on c.practice_id=p.practice_id and c.revision=t.revision
          left join ouf_onboarding.csv_row_outcome o on o.practice_id=p.practice_id and o.revision=t.revision
          left join lateral (
            select challenge_id,term_configuration from ouf_onboarding.csv_review
            where practice_id=p.practice_id and revision=t.revision and review_version<=t.version
            order by review_version desc limit 1
          ) w on true
          left join ouf_onboarding.approval_challenge q on q.challenge_id=w.challenge_id
          where p.practice_id=:p and p.tenant_id=:t and (v.state='DRAFT' or :withdrawn and v.state='REVOKED' or (v.state in ('ACTIVE','SUPERSEDED','REVOKED') and t.phase='APPROVED'))
            and p.policy_hash=cast(:policies as jsonb)#>>array[case
              when p.codelist_selection is null then 'none'
              when p.codelist_selection::jsonb#>>'{extensions,0}'='ouf.codelist.v3' then 'ouf.codelist.v3'
              else 'ouf.codelist.v2' end,coalesce(rp.contract,'none')]
        """+(lock?" for update of v for share of s,a":""))
        .param("p",practice).param("t",tenant).param("policies",canonical(policies())).param("withdrawn",withdrawn).query((r,i)->new Head(practice,tenant,
            r.getString("issuer"),r.getString("subject_id"),r.getObject("asset_id",UUID.class),r.getString("staging_ref"),
            document(r.getString("source_document")),document(r.getString("document")),document(r.getString("active_selection")),r.getInt("version"),
            Phase.valueOf(r.getString("phase")),r.getInt("revision"),r.getString("batch_id"),r.getObject("analysis_id",UUID.class),
            document(r.getString("basis")),r.getString("evidence_hash"),r.getObject("receipt_id",UUID.class),
            document(r.getString("model")),r.getObject("challenge_id",UUID.class),document(r.getString("term_configuration")),
            r.getString("challenge_status"),r.getObject("expires_at",OffsetDateTime.class)==null?null:r.getTimestamp("expires_at").toInstant(),
            r.getBoolean("expired"),r.getString("correction"),r.getBoolean("column_access_enabled"),
            document(r.getString("personal_warnings")),document(r.getString("csv_term_wait")),restore(r),r.getObject("reader_revision",Integer.class),
            r.getBoolean("meaning_enabled"),r.getString("meaning_offers")==null?null:new CsvMeaningHistory.Plan(
                document(r.getString("meaning_offers")),document(r.getString("meaning_basis")),r.getInt("meaning_origin"),
                document(r.getString("meaning_references"))),
            r.getBoolean("pending_meaning"),r.getBoolean("withdrawn"),
            RowCsvChoices.parse(document(r.getString("row_choices"))),r.getString("outcome_hash"),
            document(r.getString("opening")),r.getInt("list_version"))).optional().orElseThrow(RowModelArchive::stale);
    if (h.selection()!=null || CodelistProfiles.joint(h.pin())) {
      require((h.phase()==Phase.APPROVED || CodelistProfiles.enabled(semantic,h.selection())) && h.selection()!=null,"CODELIST_VERSION_UNSUPPORTED");
      CodelistProfiles.requireVersion(h.selection(),CodelistProfiles.version(h.selection()));
      if (h.pin()!=null) {
        h.selection().fields().forEachRemaining(e->require(e.getValue().equals(h.pin().get(e.getKey())),"CODELIST_PIN"));
        require(Objects.equals(h.selection().get("confirmedDateField"),h.pin().get("confirmedDateField")),"CODELIST_PIN");
        if (h.basis()!=null && !h.pendingMeaning()) checkProfile(h,h.basis());
        if (h.model()!=null) checkProfile(h,h.model());
      }
    }
    if (h.pin()!=null && (h.proofs()!=null || h.pin().has("typedColumns")))
      require(h.proofs()!=null && h.proofs().marker().equals(h.pin().get("typedColumns")),RowCsvReaderProofs.MISMATCH);
    if (RowLocalKey.present(h.basis()) && (!localKeyEnabled() || !h.eligible())) throw stale();
    files.resolve(h.asset(),null,null,SourceUnitProfiles.Reference.parse(h.source().get("unitProfileRef")),tenant,h.subject(),false);
    files.requireTenantOwner(h.asset(),tenant,h.subject());
    if (!"CSV".equals(h.source().path("mode").textValue()) || !"table:0".equals(h.unit().unitRef())
        || !h.sourceId().equals(files.boundSource(h.asset(),"table:0"))
        || (h.pin()==null ? h.version()!=1 : !matchesPin(h.pin(),h.source(),tenant,practice,h.asset())))
      throw stale();
    if (!h.withdrawn()) columns.csv(tenant,h.sourceId(),practice);
    return h;
  }

  private static void checkProfile(Head h,JsonNode model) {
    var profile=CodelistProfiles.profile(model);
    // The last vocabulary can leave the model, by choice or because its values stay original. The practice pin remains.
    if (profile!=null) CodelistProfiles.expect(h.pin(),profile);
  }

  /** One version of the source is approved. Each step then proves its own with {@link #approved}. */
  void requireApproved(String tenant,String source) {
    var versions=db.sql("""
        select p.practice_id from ouf_onboarding.csv_practice p left join ouf_onboarding.csv_execution x using(practice_id)
        where p.tenant_id=:t and p.source_id=:s order by x.started_at desc nulls last,p.practice_id
        """).param("t",tenant).param("s",source).query(UUID.class).list();
    RuntimeException refused=new SecurityException();
    for(var id:versions) {
      try {
        var h=head(tenant,id,false);
        if(h.phase()==Phase.APPROVED && "CONFIRMED".equals(h.challengeStatus()) && source.equals(h.sourceId())) return;
      } catch(DomainFailure | SecurityException closed) { refused=closed; }
    }
    throw refused;
  }

  private static RowCsvReading.Key readingKey(Head h,int revision,int version,String basis,String digest) {
    return new RowCsvReading.Key(h.tenant(),h.issuer(),h.subject(),h.id(),revision,version,h.asset(),h.staging(),basis,digest);
  }

  private static RowCsvReading.Key readingKey(Head h) {
    return readingKey(h,h.revision(),h.version(),hash(h.basis()),h.digest());
  }

  /** The verified columns of this revision, read from the file once. The caller has checked who asks and still compares the digest. */
  private RowCsvReading reading(Head h) {
    var key=readingKey(h);
    var reading=readings.read(key,RowCsvReading.class,
        ()->RowCsvReading.of(h.basis(),storage.getObject().get(h.staging()),h.choices(),null,h.proofs()));
    if (!reading.digest().equals(h.digest())) readings.close(key);
    return reading;
  }

  /** The values serve one verification. Every transition ends it, here at once and on the other replicas with the sweep. */
  private void closeReadings(UUID practice,Phase next) {
    // The digests of the rows follow the same model up to its publication.
    Runnable close=next.awaitsPerson() || next==Phase.APPROVED?()->readings.closeValues(practice):()->readings.close(practice);
    if (!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
      close.run();
      return;
    }
    org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
        new org.springframework.transaction.support.TransactionSynchronization() {
          @Override public void afterCompletion(int status) { close.run(); }
        });
  }

  private final java.util.concurrent.atomic.AtomicBoolean sweeping=new java.util.concurrent.atomic.AtomicBoolean();

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay=5000,
      initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void sweep() {
    if (readings.keys(RowCsvReading.Key.class).isEmpty() || !sweeping.compareAndSet(false,true)) return;
    Thread.startVirtualThread(()->{
      try { releaseReadings(); }
      finally { sweeping.set(false); }
    });
  }

  // A revocation or a new revision may arrive when nobody asks for a page, or on another replica.
  void releaseReadings() {
    for (var key:readings.keys(RowCsvReading.Key.class)) {
      boolean current=false;
      try {
        var h=head(key.tenant(),key.practice(),false);
        mandate(h,h.batch());
        current=h.phase()==Phase.VERIFYING && key.equals(readingKey(h));
      } catch (RuntimeException unproven) {
        LOG.debug("CSV_READING_RELEASED");
      }
      if (!current) readings.close(key);
    }
  }

  private Head lock(Head before) {
    var current=head(before.tenant(),before.id(),true);
    if (current.version()!=before.version()) throw stale();
    return current;
  }

  private void advance(UUID practice,Head before,Phase phase) {
    advance(practice,before,phase,null);
  }

  private void advance(UUID practice,Head before,Phase phase,String correction) {
    advance(practice,before,phase,correction,phase==Phase.STALE && correction==null);
  }

  private void advance(UUID practice,Head before,Phase phase,String correction,boolean repinned) {
    advance(practice,before,phase,correction,repinned,false);
  }

  private void advance(UUID practice,Head before,Phase phase,String correction,boolean repinned,boolean stopped) {
    if (before==null) {
      if (phase!=Phase.DRAFT) throw stale();
    } else if (stopped) {
      if(before.phase()!=Phase.CHANGES_REQUESTED || phase!=Phase.IN_REVIEW || !"INVALIDATED".equals(before.challengeStatus()))
        throw stale();
    } else if (repinned && phase==Phase.VERIFYING && before.meaning()!=null) {
      // Only a new pin may supersede an assessment without a receipt.
      switch (before.phase()) {
        case IN_REVIEW, VERIFYING, PASS -> { }
        default -> throw stale();
      }
    } else if(phase==Phase.VERIFYING && before.phase()==Phase.PASS && before.opening()!=null && versions!=null) {
      require(db.sql("select exists(select from ouf_onboarding.csv_rename_decision where practice_id=:p and revision=:r)")
          .param("p",practice).param("r",before.revision()+1).query(Boolean.class).single(),"CSV_RENAME");
    } else before.phase().check(phase);
    int expected=before==null?0:before.version();
    int revision=before==null?0:before.revision()+(phase==Phase.VERIFYING?1:0);
    int pin=before==null?0:before.pinVersion()+(repinned?1:0);
    if (db.sql("""
        update ouf_onboarding.onboarding_version set lock_version=lock_version+1,updated_at=clock_timestamp()
        where onboarding_version_id=:p and lock_version=:v and state='DRAFT'
        """).param("p",practice).param("v",expected).update()!=1) throw stale();
    db.sql("""
        insert into ouf_onboarding.csv_transition(practice_id,version,phase,revision,pin_version,correction) values(:p,:v,:s,:r,:k,:why)
        """).param("p",practice).param("v",expected+1).param("s",phase.name()).param("why",correction,java.sql.Types.VARCHAR)
        .param("r",revision).param("k",pin==0?null:pin,java.sql.Types.INTEGER).update();
    closeReadings(practice,phase);
  }

  private void advance(Head h,Phase phase) {
    advance(h.id(),h,phase);
  }

  private void savePin(UUID practice,ObjectNode pin,RowSemantic.Release release) {
    require(release.generation().isTextual(),"ROW_GENERATION");
    pin.set("catalog",release.catalog());
    pin.set("generation",release.generation());
    boolean typed=pin.has("typedColumns");
    if (typed) RowCsvReaderProofs.bounded(technicalPin(pin,true),65536);
    db.sql("""
        insert into ouf_onboarding.csv_pin(practice_id,version,document,reader_pin_hash)
        select practice_id,:v,:k,case when :typed or codelist_selection is not null then :hash end
        from ouf_onboarding.csv_practice where practice_id=:p
        """)
        .param("p",practice).param("v",pin.get("version").intValue()).param("k",canonical(pin))
        .param("typed",typed).param("hash",hash(pin)).update();
  }

  private boolean codes(Head h) {
    return h.selection()==null?semantic.codesEnabled():CodelistProfiles.enabled(semantic,h.selection());
  }

  private RowSemantic.Release catalog(Head h) {
    if (h.selection()!=null) return CodelistProfiles.catalog(semantic,h.selection(),h.tenant(),h.proofs()!=null,false);
    return h.proofs()==null?semantic.catalog(h.tenant()):semantic.readerCatalog(h.tenant(),false);
  }

  private void live(Head h) {
    if (h.pin()==null) throw stale();
    var release=catalog(h);
    if (!release.matches(h.pin()) && (h.phase()!=Phase.IN_REVIEW || !reviewBindingsMatch(h,release))) throw stale();
  }

  private boolean reviewBindingsMatch(Head h,RowSemantic.Release release) {
    if (h.meaning()!=null && !release.matches(h.pin())) {
      if (h.phase()==Phase.IN_REVIEW && !termPublication(h)) requestRefresh(h);
      return false;
    }
    if (CodelistPractice.present(h.model()) && (!codes(h) || !release.matches(h.pin()))) return false;
    var selection=new RowCsvTerms(h.model(),h.pin(),localKeyEnabled());
    var reply=semantic.terms(h.tenant(),selection.request(release.catalog(),release.generation()));
    return selection.sameBindings(h.terms(),reply,release.catalog(),release.generation());
  }

  private boolean duplicate(Head h) { return !h.phase().closed() && execution.alreadyPublished(h.id()); }

  // The exchange closes this answer to one next step. The first read tells about an earlier publication.
  private static Map<String,Object> opened(Head h) {
    return opened(h.id(),h.source());
  }

  static Map<String,Object> opened(UUID id,JsonNode source) {
    return CsvContinuation.of(id,source,1,0,null,null,null).result("DRAFT");
  }

  private CsvContinuation continuation(Head h) {
    var basis=h.meaning()!=null?hash(h.meaning().basis()):h.basis()==null?null:proposalHash(h);
    return CsvContinuation.of(h.id(),h.source(),h.version(),h.revision(),basis,
        h.phase()==Phase.STALE || h.phase()==Phase.DRAFT?null:h.receipt(),h.challengeStatus());
  }

  private Head replay(PrincipalContext p,UUID key,String digest) {
    return db.sql("""
        select practice_id,request_hash from ouf_onboarding.csv_practice
        where tenant_id=:t and issuer=:i and subject_id=:s and command_key=:k
        """).param("t",p.tenantId()).param("i",p.issuer()).param("s",p.subjectId()).param("k",key)
        .query((r,i)->{
          if (!digest.equals(r.getString(2))) throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
          return r.getObject(1,UUID.class);
        }).optional().map(id->{
          // The command of an analysis that has lost its draft must not take it back.
          if (resumed(id)) throw files.fileInUse(db.sql("select asset_id from ouf_onboarding.csv_practice where practice_id=:p")
              .param("p",id).query(UUID.class).single(),"table:0",p);
          return head(p.tenantId(),id,false);
        }).orElse(null);
  }

  private boolean resumed(UUID practice) {
    return db.sql("select exists(select from ouf_onboarding.csv_practice where predecessor=:p)").param("p",practice)
        .query(Boolean.class).single();
  }

  private record Unshown(UUID practice,String source) {}

  /**
   * A draft on this file that no card has ever shown. Its analysis may have lost the mandate, and nobody can go on with
   * it: the next analysis of the same person takes its place.
   */
  private Optional<Unshown> unshown(UUID asset,PrincipalContext p) {
    return db.sql("""
        select p.practice_id,p.source_id from ouf_onboarding.csv_practice p
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.state='DRAFT'
        where p.asset_id=:a and (p.tenant_id,p.issuer,p.subject_id)=(:t,:i,:s)
          and not exists(select from ouf_onboarding.csv_practice n where n.predecessor=p.practice_id)
          and not exists(select from ouf_onboarding.csv_review r where r.practice_id=p.practice_id)
        """).param("a",asset).param("t",p.tenantId()).param("i",p.issuer()).param("s",p.subjectId())
        .query((r,i)->new Unshown(r.getObject(1,UUID.class),r.getString(2))).optional();
  }

  /** Under the lock of the draft and of its file: from here on the earlier analysis cannot write any more. */
  private void takeOver(Unshown draft,UUID asset,String source,PrincipalContext p) {
    // Another analysis was faster, or a card has been prepared meanwhile.
    if (unshown(asset,p).filter(draft::equals).isEmpty()) throw files.fileInUse(asset,"table:0",p);
    db.sql("""
        update ouf_onboarding.onboarding_version set state='REVOKED',frozen_at=clock_timestamp(),updated_at=clock_timestamp(),
          configuration_hash='sha256:'||encode(sha256(convert_to(configuration::text,'UTF8')),'hex')
        where onboarding_version_id=:p
        """).param("p",draft.practice()).update();
    if (!source.equals(draft.source())) files.moveUnit(asset,"table:0",draft.source(),source);
  }

  // The profile may have just counted these rows. The stored file is read and its digest verified in any case.
  private RowCsvTally.Counted counted(UUID asset,String staging,String delimiter,String contract,byte[] bytes) {
    return readings.read(new RowCsvTally.Key(asset,staging,RowCsv.digest(bytes),delimiter,contract),RowCsvTally.Counted.class,
        ()->RowCsv.count(delimiter,bytes,RowCsvReaderProofs.contract(contract)));
  }

  public Map<String,Object> open(PrincipalContext p,JsonNode args,String correlation) {
    delegated(p);
    authorize(p,CREATE,null,"COMMAND");
    boolean typed=args.has("readerProofsContract");
    boolean chosen=args.has("extensions");
    String newest=semantic.thirdEnabled()?CodelistProfiles.V3:semantic.jointEnabled()?CodelistProfiles.V2:null;
    var selection=chosen?CodelistCsvV2.selection(args,CodelistProfiles.enabled(semantic,args))
        :newest==null?null:CodelistCsvV2.selection(newest);
    // Only the switch decides whether the person has to choose the list.
    require(args.has("destination")==(versions!=null),"ROW_ARGUMENTS");
    if (versions!=null) CsvComparison.SCHEMA.part("create",args);
    boolean replaces=CsvVersions.replaces(args);
    int width=args.size()-(chosen?selection.size():0)-(versions==null?0:1);
    require(RowV2.is(args) && (typed || width==4),"ROW_ARGUMENTS");
    if (typed) require(args.has("assetId") && args.has("commandKey") && args.has("unitProfileRef"),"ROW_ARGUMENTS");
    String contract=args.path("readerProofsContract").textValue();
    if (typed) require(typedEnabled() && contract!=null && RowCsvReaderProofs.contracts().contains(contract),
        RowCsvReaderProofs.DISABLED);
    var rule=typed?openingRule(contract):null;
    if (typed) {
      require(width==8 && args.hasNonNull("analysisId"),RowCsvReaderProofs.BINDING);
      RowCsvReaderBinding.revision(args);
      require(args.path("batchId").asText().matches("[a-f0-9]{64}") && args.path("batchId").isTextual(),
          RowCsvReaderProofs.BINDING);
      uuid(args.path("analysisId"));
    }
    var key=uuid(args.path("commandKey"));
    var asset=uuid(args.path("assetId"));
    var ref=SourceUnitProfiles.Reference.parse(args.path("unitProfileRef"));
    require("table:0".equals(ref.unitRef()),"ROW_UNIT");
    String digest=hash(args),tenant=p.tenantId(),subject=p.subjectId();
    if (files.tenantOwnerProven(asset,tenant,subject)) UploadedFileExpiry.requireAvailable(db,asset);
    var prior=replay(p,key,digest);
    if (prior!=null) return finishOpening(p,prior);
    String policyHash=practicePolicy(contract,selection==null?null:CodelistProfiles.selected(selection));
    files.resolve(asset,null,null,ref,tenant,subject);
    files.requireTenantOwner(asset,tenant,subject);
    var file=files.asset(asset);
    var profile=files.fileProfile(asset,ref.profileId());
    require("PROFILED".equals(file.get("status")) && "CSV".equals(profile.get("format")),"ROW_UNIT");
    var destination=args.path("destination");
    var owner=new CsvVersions.Owner(tenant,p.issuer(),subject);
    if (replaces) versions.base(owner,destination);
    var idle=unshown(asset,p).orElse(null);
    // A new list keeps the source of the draft, unless that was the update of a published one.
    boolean kept=!replaces && idle!=null && db.sql("select base_practice is null from ouf_onboarding.csv_practice where practice_id=:p")
        .param("p",idle.practice()).query(Boolean.class).single();
    String staging=(String)file.get("staging_ref"),sourceId=replaces?destination.get("sourceId").asText()
        :kept?idle.source():"csv-"+UUID.randomUUID();
    var metadata=ManagedReviewSnapshot.object(profile.get("metadata"));
    // Before the file: the one of a finished practice may be gone, and the answer must stay the same.
    if (idle==null) files.scopedAsset(file,"table:0",sourceId,p);
    var bytes=storage.getObject().get(staging);
    var headers=JSON.createArrayNode();
    for (var field:ManagedReviewSnapshot.list(profile.get("inferred_schema")))
      headers.add((String)ManagedReviewSnapshot.object(field).get("name"));
    var delimiter=Objects.toString(metadata.get("delimiter"),"");
    var retained=files.retainedUnit(profile,ref);
    JsonNode ownerUnit=JSON.valueToTree(retained.asMap());
    var proofs=typed?counted(asset,staging,delimiter,contract,bytes).proofs(sourceId,ownerUnit,schema,rule):null;
    var source=typed?proofs.source():RowCsv.source(sourceId,ownerUnit,schema,delimiter,bytes);
    require(ref.equals(SourceUnitProfiles.chatTable(source)),"ROW_PROFILE_DRIFT");
    if (typed) proofs.envelope();
    if (selection!=null && selection.has("confirmedDateField"))
      require(source.path("projection").path("columns").has(selection.get("confirmedDateField").asText()),"CODELIST_DATE");
    require(headers.equals(source.at("/projection/header")),"ROW_PROFILE_DRIFT");
    if (!files.confirmed(asset,headers)) throw new SecurityException();
    long rows=source.at("/observed/rowCount").longValue();
    require(rows>0,"CSV_COUNTS");
    try { limits.check(rows,headers.size()); }
    catch (IllegalArgumentException refused) { throw CsvLimits.failure(refused); }
    require(source.at("/observed/fileHash").asText().equals(file.get("content_hash")),"CSV_HASH");
    Head draft=tx.execute(status->{
      db.sql("select pg_advisory_xact_lock(hashtextextended(:k,107))").param("k",key.toString()).query((r,i)->true).single();
      var past=replay(p,key,digest);
      if (past!=null) return past;
      // The draft before its file, as in every other step of a practice.
      if (idle!=null) db.sql("select onboarding_version_id from ouf_onboarding.onboarding_version where onboarding_version_id=:p for update")
          .param("p",idle.practice()).query(UUID.class).single();
      db.sql("select asset_id from ouf_onboarding.managed_file_asset where asset_id=:a for update")
          .param("a",asset).query(UUID.class).single();
      UploadedFileExpiry.requireAvailable(db,asset);
      authorize(p,CREATE,null,"COMMAND");
      files.resolve(asset,null,null,ref,tenant,subject);
      if (idle==null) files.scopedAsset(files.asset(asset),"table:0",sourceId,p);
      var actor=new OnboardingService.Actor(subject,"HUMAN_USER",Set.of(CREATE));
      if (replaces) {
        // Two files for the same version may be prepared together: the first one that UDP promotes wins.
        db.sql("select source_id from ouf_onboarding.source where source_id=:s for update").param("s",sourceId).query(String.class).single();
        versions.base(owner,destination);
      } else if (!kept) onboarding.createSource(sourceId,sourceId,"INTERNAL_MANAGED","MANAGED",subject,
          ManagedFileService.managedMetadata(asset,ref.profileId(),file.get("content_hash"),tenant),actor,correlation);
      if (idle!=null) takeOver(idle,asset,sourceId,p);
      files.bindUnit(asset,"table:0",sourceId);
      var config=Map.<String,Object>of("extractionProfile",Map.of("selection",Map.of("assetId",asset.toString(),
          "fileProfileId",ref.profileId().toString(),"unitProfileRef",retained.asMap()),
          "runtime",Map.of("stagingRef",staging,"contentHash",file.get("content_hash"))));
      UUID practice=(UUID)onboarding.createVersion(sourceId,config,actor,correlation).get("onboarding_version_id");
      db.sql("""
          insert into ouf_onboarding.csv_practice(practice_id,tenant_id,issuer,subject_id,source_id,asset_id,
              profile_id,staging_ref,source_document,policy_hash,command_key,request_hash,column_access_enabled,codelist_selection,meaning_enabled,
              opening,base_practice,predecessor,list_version)
          values(:p,:t,:i,:s,:source,:a,:profile,:staging,:doc,:policy,:key,:hash,:eligible,:selection,:meaning,
              :opening,:base,:predecessor,(select coalesce(max(list_version),0)+1 from ouf_onboarding.csv_practice where source_id=:source))
          """).param("p",practice).param("t",tenant).param("i",p.issuer()).param("s",subject).param("source",sourceId)
          .param("a",asset).param("profile",ref.profileId()).param("staging",staging).param("doc",canonical(source))
          .param("policy",policyHash).param("key",key).param("hash",digest).param("eligible",true)
          .param("meaning",meaningEnabled).param("opening",versions==null?null:canonical(args),java.sql.Types.VARCHAR)
          .param("predecessor",idle==null?null:idle.practice(),java.sql.Types.OTHER)
          .param("base",replaces?uuid(destination.get("basePracticeRef")):null,java.sql.Types.OTHER)
          .param("selection",selection==null?null:canonical(selection),java.sql.Types.VARCHAR).update();
      if (typed) db.sql("""
          insert into ouf_onboarding.csv_reader_proofs(practice_id,contract,full_document,full_hash,transport,proof_hash,initial_revision)
          values(:id,:contract,:full,:digest,:transport,:proof,:initial)
          """).param("id",practice).param("contract",contract)
          .param("full",canonical(proofs.full())).param("digest",hash(proofs.full()))
          .param("initial",RowCsvReaderBinding.revision(args))
          .param("transport",canonical(proofs.transport())).param("proof",hash(proofs.transport())).update();
      db.sql("insert into ouf_onboarding.csv_catalog_epoch(tenant_id) values(:t) on conflict do nothing")
          .param("t",tenant).update();
      advance(practice,null,Phase.DRAFT);
      var created=head(tenant,practice,false);
      if (typed) {
        String batch=args.get("batchId").textValue();
        mandate(created,batch,false);
        bind(created,batch,uuid(args.get("analysisId")));
      }
      return created;
    });
    readings.close(asset); // The proof is saved: its counts have no other use.
    return finishOpening(p,draft);
  }

  // The intent and native draft survive a catalog outage. Retry the same
  // command to complete the pin, without allocating a second source or version.
  private Map<String,Object> finishOpening(PrincipalContext actor,Head draft) {
    if (draft.pin()!=null) return opened(draft);
    long epoch=catalogEpoch(draft.tenant(),false);
    var release=catalog(draft);
    return tx.execute(status->{
      // Take the lock before the join so a waiting opener sees the committed pin
      // even when installing it did not increment the native draft version.
      db.sql("select practice_id from ouf_onboarding.csv_practice where practice_id=:p for update")
          .param("p",draft.id()).query(UUID.class).single();
      var current=head(draft.tenant(),draft.id(),true);
      current.owner(actor);
      authorize(actor,CREATE,null,"COMMAND");
      if (current.pin()!=null) return opened(current);
      // If the scan began while we were reading, only a fresh catalog read can finish this command.
      if (catalogEpoch(draft.tenant(),true)!=epoch)
        throw SourceApiService.failure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ROW_PIN_PENDING",true);
      var source=current.source();
      var asset=current.asset();
      var practice=current.id();
      var pin=initialPin(current.tenant(),practice,asset,source,current.proofs(),since);
      if (current.selection()!=null) {
        pin.setAll(current.selection());
        var day=db.sql("select (created_at at time zone 'UTC')::date from ouf_onboarding.managed_file_asset where asset_id=:id")
            .param("id",asset).query(LocalDate.class).single();
        pin.put("observedDate",day.toString());
      } else if (semantic.codesEnabled()) {
        CodelistPractice.negotiate(pin);
        pin.put("observedDate",LocalDate.now(ZoneOffset.UTC).toString());
      }
      savePin(practice,pin,release);
      return opened(current);
    });
  }

  static ObjectNode initialPin(String tenant,UUID practice,UUID asset,JsonNode source,RowCsvReaderProofs proofs,String since) {
    var pin=JSON.createObjectNode().put("tenant",tenant).put("sourceId",source.required("sourceId").asText())
        .put("practiceRef",practice.toString()).put("assetId",asset.toString()).put("profileHash",hash(source))
        .put("fileHash",source.at("/observed/fileHash").asText()).put("version",1).put("state","ACTIVE").put("eligibleFrom",since);
    pin.set("unitProfileRef",source.get("unitProfileRef"));
    if (proofs!=null) pin.set("typedColumns",proofs.marker());
    pin.set("contracts",JSON.valueToTree(RowV2.CONTRACTS));
    for (String field:List.of("classifications","sharedLists","points")) pin.putArray(field);
    return pin;
  }

  private long catalogEpoch(String tenant,boolean lock) {
    return db.sql("select epoch from ouf_onboarding.csv_catalog_epoch where tenant_id=:t"+(lock?" for share":""))
        .param("t",tenant).query(Long.class).single();
  }

  static boolean matchesPin(JsonNode pin,JsonNode source,String tenant,UUID practice,UUID asset) {
    return tenant.equals(pin.path("tenant").textValue()) && practice.toString().equals(pin.path("practiceRef").textValue())
        && asset.toString().equals(pin.path("assetId").textValue()) && "ACTIVE".equals(pin.path("state").textValue())
        && source.required("sourceId").equals(pin.get("sourceId"))
        && source.required("unitProfileRef").equals(pin.get("unitProfileRef"))
        && source.at("/observed/fileHash").equals(pin.get("fileHash"))
        && hash(source).equals(pin.path("profileHash").textValue());
  }

  // Resolve only identity and native state before authorizing access to the frozen material.
  private Head serviceHead(PrincipalContext actor,UUID selector,String capability,PrincipalContext human) {
    boolean get=PIN.equals(capability);
    boolean viaMcp=get && !mcp.isBlank() && mcp.equals(actor.servicePrincipalId());
    if (actor.actorType()!=PrincipalContext.ActorType.SERVICE || !actor.scopes().equals(Set.of(capability))
        || viaMcp!=(human!=null) || !viaMcp && (verifier.isBlank() || !verifier.equals(actor.servicePrincipalId())))
      throw new SecurityException();
    if (viaMcp) delegated(human);
    record Target(UUID id,String source,String issuer,String subject) {}
    var target=db.sql("""
        select p.practice_id,p.source_id,p.issuer,p.subject_id from ouf_onboarding.csv_practice p
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id
          and v.source_id=p.source_id and (v.state='DRAFT' or (:receipt and v.state='ACTIVE'))
        where p.tenant_id=:t and
        """+(get?"p.profile_id=:id":"p.practice_id=:id"))
        .param("receipt",RowModelService.ATTEST.equals(capability)).param("id",selector).param("t",actor.tenantId()).query((r,i)->new Target(r.getObject(1,UUID.class),
            r.getString(2),r.getString(3),r.getString(4))).optional().orElseThrow(SecurityException::new);
    if (viaMcp && (!actor.tenantId().equals(human.tenantId()) || !target.issuer().equals(human.issuer())
        || !target.subject().equals(human.subjectId()))) throw new SecurityException();
    grants.requireCsv(actor,target.source(),capability);
    var h=head(actor.tenantId(),target.id(),false);
    if (!target.source().equals(h.sourceId())) throw stale();
    return h;
  }

  static ObjectNode technicalPin(ObjectNode stored,boolean eligible) {
    var pin=stored.deepCopy();
    if (CodelistProfiles.joint(pin)) pin.remove(List.of("sourceCurrent","observedDate","confirmedDateField"));
    // Classified pairs and sentinels are not public profile metadata.
    pin.putArray("classifications");
    if (eligible) pin.put("accessPolicyRef",RowV2.CSV_POLICY);
    return pin;
  }

  public ObjectNode pin(PrincipalContext actor,Supplier<PrincipalContext> owner,UUID profile,int version) {
    return pin(actor,owner,profile,version,null);
  }

  public ObjectNode pin(PrincipalContext actor,Supplier<PrincipalContext> owner,UUID profile,int version,JsonNode context) {
    return frozen(actor,owner,profile,version,context,true,h->{
      boolean compact=Objects.equals(mcp,actor.servicePrincipalId());
      // Reader proofs already belong to a batch. Only a first codelist proposal is still provisional.
      if (h.batch()==null && h.proofs()!=null) throw new SecurityException();
      var analyses=h.proofs()!=null || !compact && codes(h) && h.pin().has("extensions") ? verifications(h) : settled(h);
      return projectPin(h,compact,context==null,analyses);
    });
  }

  // Only after checking the current mandate under the practice lock.
  private static Set<UUID> settled(Head h) { return h.analysis()==null ? Set.of() : Set.of(h.analysis()); }

  private ObjectNode projectPin(Head h,boolean compact,boolean discovery,Set<UUID> analyses) {
    var pin=technicalPin(h.pin(),h.eligible());
    if (!compact && codes(h) && pin.has("extensions")) CodelistCheckpoint.attestations(db,pin,analyses);
    // Historical practices and verification requests with batch selectors retain the technical wire format.
    if (!compact && (!discovery || !h.eligible())) return withReaders(pin,h.proofs());
    var profile=files.fileProfile(h.asset(),h.unit().profileId());
    var metadata=ManagedReviewSnapshot.object(profile.get("metadata"));
    if (compact) return CodelistChatProjection.csvPin(pin,h.source(),h.proofs(),metadata);
    return semanticPin(pin,h.source(),h.proofs(),metadata);
  }

  private static ObjectNode withReaders(ObjectNode pin,RowCsvReaderProofs proofs) {
    if (proofs==null) return pin;
    pin.set("readerProofs",proofs.transport());
    return RowCsvReaderProofs.bounded(pin,MAX_BYTES);
  }

  static ObjectNode semanticPin(ObjectNode pin,ObjectNode source,RowCsvReaderProofs proofs,Map<?,?> metadata) {
    var answer=JSON.createObjectNode();
    answer.set("csvPin",CodelistChatProjection.csvPin(pin,source,proofs,metadata));
    answer.set("csvSource",CodelistChatProjection.csvSource(source,proofs));
    answer.set("pin",withReaders(pin,proofs));
    return RowCsvReaderProofs.bounded(answer,MAX_BYTES);
  }

  public ObjectNode source(PrincipalContext actor,Supplier<PrincipalContext> owner,UUID profile,int version) {
    if (mcp.isBlank() || !mcp.equals(actor.servicePrincipalId())) throw new SecurityException();
    return frozen(actor,owner,profile,version,null,false,h->CodelistChatProjection.csvSource(h.source(),h.proofs()));
  }

  private ObjectNode frozen(PrincipalContext actor,Supplier<PrincipalContext> owner,UUID profile,int version,
                            JsonNode context,boolean pin,java.util.function.Function<Head,ObjectNode> projection) {
    var human=owner.get();
    var h=serviceHead(actor,profile,PIN,human);
    if (h.pin()==null) throw SourceApiService.failure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ROW_PIN_PENDING",false);
    if (!profile.equals(h.unit().profileId()) || h.unit().profileVersion()!=version || h.phase().closed()) throw stale();
    // Semantic searches classes and properties before any verification: the profile alone selects the practice.
    boolean search=context==null && !Objects.equals(mcp,actor.servicePrincipalId());
    if (pin && h.proofs()!=null && !search) {
      require(context!=null,RowCsvReaderProofs.BINDING);
      RowCsvReaderBinding.check(context,h.id(),h.batch(),h.analysis(),h.readerRevision());
    } else require(context==null,"ROW_ARGUMENTS");
    if (Objects.equals(mcp,actor.servicePrincipalId()) && !files.confirmed(h.asset(),h.source().at("/projection/header")))
      throw new SecurityException();
    live(h);
    return tx.execute(status->{
      var current=lock(h);
      if (!Objects.equals(human,owner.get())) throw new SecurityException();
      if (human!=null) current.owner(human);
      grants.requireCsv(actor,current.sourceId(),PIN);
      return projection.apply(current);
    });
  }

  // What has already been commanded: the verification, and its review by the person.
  private void mandate(Head h,String batch) { mandate(h,batch,true); }

  private void mandate(Head h,String batch,boolean continuing) {
    archive.tableMandate(h.tenant(),h.subject(),h.issuer(),batch,h.asset(),h.unit(),continuing);
  }

  private record Verification(String batch,UUID analysis) {}

  // The analyses whose evidence Semantic may see now. Before the first revision, concurrent attempts
  // each keep their own; one that lost its mandate drops out without stopping the others.
  // With none, Semantic still needs the pin to search classes and properties: it gets no evidence.
  private Set<UUID> verifications(Head h) {
    if (h.batch()!=null) {
      mandate(h,h.batch(),h.revision()>0);
      return Set.of(h.analysis());
    }
    var live=new HashSet<UUID>();
    for (var attempt:db.sql("""
        select distinct batch_id,analysis_id from ouf_onboarding.csv_pending_verification
        where practice_id=:p and draft_version=:v and expires_at>clock_timestamp()
        """).param("p",h.id()).param("v",h.version())
        .query((r,i)->new Verification(r.getString(1),r.getObject(2,UUID.class))).list()) {
      try { mandate(h,attempt.batch(),h.revision()>0); }
      catch (SecurityException lost) { continue; }
      live.add(attempt.analysis());
    }
    return live;
  }

  private void bind(Head h,String batch,UUID analysis) {
    if (h.batch()!=null) {
      if (!batch.equals(h.batch()) || !analysis.equals(h.analysis())) throw stale();
      return;
    }
    var digest=hash(JSON.valueToTree(List.of(h.tenant(),h.issuer(),h.subject(),h.id(),h.asset(),h.unit(),batch,analysis)));
    if (db.sql("""
        insert into ouf_onboarding.row_csv_binding(practice_id,tenant_id,issuer,subject_id,batch_id,analysis_id,
          unit_pin,draft_version,binding_hash) values(:p,:t,:i,:s,:b,:a,:pin,:v,:h) on conflict do nothing
        """).param("p",h.id()).param("t",h.tenant()).param("i",h.issuer()).param("s",h.subject())
        .param("b",batch).param("a",analysis).param("pin",canonical(JSON.valueToTree(h.unit().asMap())))
        .param("v",h.version()).param("h",digest).update()!=1) throw stale();
  }

  private void proposalAuthority(PrincipalContext actor,Head h,String batch) { proposalAuthority(actor,h,batch,false); }

  private void proposalAuthority(PrincipalContext actor,Head h,String batch,boolean continuing) {
    CsvResponseTime.check();
    delegated(actor);
    h.owner(actor);
    authorize(actor,PREPARE,h.sourceId(),"COMMAND");
    mandate(h,batch,continuing);
  }

  private void readAuthority(PrincipalContext actor,Head h) {
    delegated(actor);
    h.owner(actor);
    if (!"table:0".equals(h.unit().unitRef()) || h.pin()==null) throw stale();
    authorize(actor,READ,h.sourceId(),"READ");
    mandate(h,h.batch());
  }

  private void metadataAuthority(PrincipalContext actor,Head h,MeaningMetadata.Query query) {
    delegated(actor);
    h.owner(actor);
    authorize(actor,READ,h.sourceId(),"READ");
    authorize(actor,"ouf.managed-source.preview",null,"READ");
    query.matches(h.revision(),h.analysis(),h.batch(),JSON.valueToTree(h.unit().asMap()));
    if(h.batch()==null || h.pin()==null || !files.confirmed(h.asset(),h.source().at("/projection/header")))
      throw new SecurityException();
    mandate(h,h.batch(),false);
    if(h.phase()==Phase.IN_REVIEW && (h.expired() || !"CREATED".equals(h.challengeStatus()))
        || h.phase().decided() && h.phase()!=Phase.APPROVED || h.phase()==Phase.STALE) throw stale();
  }

  private void discoveryAuthority(PrincipalContext actor,Head h,MeaningMetadata.Query query,
                                  CsvDiscoveryEligibility.Command cmd) {
    if(cmd==null) metadataAuthority(actor,h,query);
    else {
      RowCsvAccess.authority(columnAccess,actor.actorType()==PrincipalContext.ActorType.HUMAN
          && actor.servicePrincipalId()==null);
      h.owner(actor);
      authorize(actor,RowModelService.REVIEW,h.sourceId(),"COMMAND");
      if(!cmd.challenge().equals(h.challenge()) || !files.confirmed(h.asset(),h.source().at("/projection/header")))
        throw stale();
      mandate(h,h.batch(),false);
    }
    if(h.phase()!=Phase.IN_REVIEW || h.expired() || !"CREATED".equals(h.challengeStatus())
        || h.withdrawn() || h.receipt()==null || h.terms()==null || h.model()==null) throw stale();
    if(!columnAccess || !h.eligible() || h.meaning()==null || !h.meaningEnabled()) throw new SecurityException();
    if(!h.source().equals(h.model().get("source")) || !RowDraft.basis(h.model()).equals(h.basis())
        || !h.pin().get("catalog").equals(h.model().get("catalog")) || h.revision()!=h.model().path("revision").asInt()
        || !"PASS".equals(h.model().at("/result/status").textValue())) throw stale();
  }

  record DiscoveryCard(TermContext context,String configuration,ObjectNode pin,ObjectNode model,ObjectNode terms,long epoch,JsonNode choice) {
    CsvDiscoveryEvidence.Scope scope(int ordinal) {
      return CsvDiscoveryEvidence.Scope.of(pin,model,terms,context.challenge(),ordinal,CsvDiscoveryEvidence.visibility(configuration,choice));
    }
  }

  // The separate lock statement ensures that a waiter observes the winner's committed transition.
  DiscoveryCard discoveryCard(PrincipalContext actor,UUID challenge,CsvDiscoveryDelivery delivery,
                              int ordinal,boolean locked) {
    var id=delivery==null?challenge(actor.tenantId(),challenge).orElseThrow(SecurityException::new):delivery.practice();
    if(locked) db.sql("select lock_version from ouf_onboarding.onboarding_version where onboarding_version_id=:p for update")
        .param("p",id).query(Integer.class).single();
    Head h;
    if(delivery!=null) {
      h=head(actor.tenantId(),id,false);
      var batch=delivery.body().get("batchId").textValue();
      proposalAuthority(actor,h,batch);
      if(!batch.equals(h.batch()) || !h.analysis().toString().equals(delivery.body().get("analysisId").textValue()))
        throw CsvDiscoveryOffers.stale();
    } else {
      if(actor.servicePrincipalId()!=null) throw new SecurityException();
      h=reviewer(actor,id);
      mandate(h,h.batch(),false);
    }
    if(!columnAccess || !h.eligible() || !h.meaningEnabled() || h.withdrawn()) throw new SecurityException();
    if(h.phase()!=Phase.IN_REVIEW || !challenge.equals(h.challenge()) || h.expired()
        || !"CREATED".equals(h.challengeStatus()) || h.termWait()!=null || h.meaning()==null
        || h.receipt()==null || h.terms()==null || h.model()==null || h.warnings()==null
        || !"PASS".equals(h.model().at("/result/status").textValue())
        || !h.pin().get("catalog").equals(h.model().get("catalog"))
        || !files.confirmed(h.asset(),h.source().at("/projection/header"))) throw CsvDiscoveryOffers.stale();
    var configuration=configuration(h);
    if(locked && !db.sql("""
        select exists(select from ouf_onboarding.approval_challenge where challenge_id=:c
          and onboarding_version_id=:p and config_revision=:v and configuration_hash=:h
          and status='CREATED' and expires_at>clock_timestamp() for update)
        """).param("c",challenge).param("p",id).param("v",h.version()).param("h",configuration)
        .query(Boolean.class).single()) throw CsvDiscoveryOffers.stale();
    var publication=VisibilityWire.uuid(h.pin().at("/catalog/publicationSetId"));
    if(delivery!=null && (h.version()!=delivery.version() || h.revision()!=delivery.update().get("revision").intValue()
        || !publication.toString().equals(delivery.update().get("publicationSetId").textValue())
        || !configuration.equals(delivery.update().get("configurationHash").textValue()))) throw CsvDiscoveryOffers.stale();
    JsonNode choice=null;
    if(ordinal>=0) {
      if(!"VALUE".equals(h.meaning().offers().path("columns").path(ordinal).path("use").textValue()))
        throw CsvDiscoveryOffers.stale();
      choice=meanings.discoveryChoice(id,h.version(),ordinal,snapshot(h));
      if(choice!=null && (!choice.path("open").asBoolean() || "EXCLUDE".equals(choice.path("action").asText())))
        throw new SecurityException();
    }
    return new DiscoveryCard(termContext(h,challenge),configuration,h.pin(),h.model(),h.terms(),catalogEpoch(h.tenant(),locked),choice);
  }

  ObjectNode current(CsvDiscoveryEvidence.Access access,CsvDiscoveryEvidence evidence) {
    if(grants.active().isEmpty()) throw CsvDiscoveryEvidence.waiting(5);
    return discovery(access.owner(),access.query(),null,evidence);
  }

  /** One column of the current review. No mutation of the review, selection, version or model. */
  ObjectNode discovery(PrincipalContext actor,MeaningMetadata.Query query,CsvDiscoveryEligibility.Command cmd,
                       CsvDiscoveryEvidence evidence) {
    var id=cmd==null?query.practice():challenge(actor.tenantId(),cmd.challenge()).orElseThrow(SecurityException::new);
    int ordinal=cmd==null?query.ordinal():cmd.ordinal();
    var h=head(actor.tenantId(),id,false);
    discoveryAuthority(actor,h,query,cmd);
    var replay=evidence.replay(actor,cmd);
    if(replay!=null) return replay;
    if(h.termWait()!=null || termPublication(h) || h.warnings()==null) {
      if(cmd!=null) throw stale();
      return CsvDiscoveryClassification.pending().response();
    }
    var configuration=configuration(h);
    if(cmd!=null) RowCsvAccess.current(cmd,h.version(),configuration);
    var column=h.meaning().offers().path("columns").path(ordinal);
    if(column.path("ordinal").asInt(-1)!=ordinal) throw stale();
    long epoch=catalogEpoch(h.tenant(),false);
    var selected=meanings.discoveryChoice(id,h.version(),ordinal,snapshot(h));
    var scope=CsvDiscoveryEvidence.Scope.of(h.pin(),h.model(),h.terms(),h.challenge(),ordinal,
        CsvDiscoveryEvidence.visibility(configuration,selected));
    var inputs=evidence.inputs(scope,h.model(),h.terms(),cmd,false);
    if(query!=null && query.evidence()!=null && inputs.lexicon()==null)
      throw new DomainFailure(org.springframework.http.HttpStatus.FORBIDDEN,"DISCOVERY_NOT_AUTHORIZED","DISCOVERY_NOT_AUTHORIZED");
    var decision=evidence.guard(h.tenant(),"SCAN:"+id+":"+ordinal,()->CsvDiscoveryEligibility.classify(
        h.model(),ordinal,column.path("use").textValue(),h.warnings(),selected,inputs.lexicon(),inputs.confirmed(),
        inputs.label(),()->storage.getObject().get(h.staging()),evidence.progress(scope,inputs.scan())));
    if(decision.state()==CsvDiscoveryClassification.State.ALLOWED
        || decision.state()==CsvDiscoveryClassification.State.NEEDS_MEANING) {
      var release=evidence.guard(h.tenant(),"CATALOG",()->catalog(h));
      if(!release.matches(h.pin()) || !evidence.guard(h.tenant(),"BINDINGS:"+hash(h.terms()),
          ()->reviewBindingsMatch(h,release))) throw stale();
    }
    return tx.execute(status->{
      CsvResponseTime.check();
      var current=lock(h);
      discoveryAuthority(actor,current,query,cmd);
      if(current.termWait()!=null || termPublication(current) || !h.challenge().equals(current.challenge())
          || catalogEpoch(h.tenant(),true)!=epoch || !db.sql("""
              select exists(select from ouf_onboarding.approval_challenge where challenge_id=:c
                and onboarding_version_id=:p and config_revision=:v and configuration_hash=:h
                and status='CREATED' and expires_at>clock_timestamp() for update)
              """).param("c",h.challenge()).param("p",id).param("v",h.version()).param("h",configuration)
              .query(Boolean.class).single()) throw stale();
      var prior=evidence.replay(actor,cmd);
      if(prior!=null) return prior;
      if(!inputs.equals(evidence.inputs(scope,current.model(),current.terms(),cmd,true))) throw stale();
      return evidence.record(actor,scope,inputs,decision,cmd,query!=null && query.evidence()!=null);
    });
  }

  ObjectNode meaningMetadata(PrincipalContext actor,MeaningMetadata.Query query,MeaningMetadata metadata) {
    var h=head(actor.tenantId(),query.practice(),false);
    metadataAuthority(actor,h,query);
    if(!columnAccess || !h.eligible() || h.receipt()==null || h.terms()==null || h.termWait()!=null
        || h.phase()!=Phase.IN_REVIEW && h.phase()!=Phase.APPROVED)
      return MeaningMetadata.local("PROFILE_CLASSIFICATION_PENDING");
    if(!h.source().equals(h.model().get("source")) || !RowDraft.basis(h.model()).equals(h.basis())
        || !h.pin().get("catalog").equals(h.model().get("catalog")) || h.revision()!=h.model().path("revision").asInt()
        || !"PASS".equals(h.model().at("/result/status").textValue())) throw stale();
    var choice=h.meaning()==null?null:snapshot(h);
    if(choice!=null && !choice.settled()) return MeaningMetadata.local("PROFILE_CLASSIFICATION_PENDING");
    if(h.warnings()==null || h.warnings().has(h.source().at("/projection/header").path(query.ordinal()).asText()))
      return MeaningMetadata.local("COLUMN_RESTRICTED");
    var epoch=catalogEpoch(h.tenant(),false);
    var release=catalog(h);
    if(!release.matches(h.pin()) || !reviewBindingsMatch(h,release)) throw stale();
    var result=metadata.project(h.pin(),h.model(),h.challenge(),h.terms(),query.ordinal(),
        choice,()->storage.getObject().get(h.staging()));
    return tx.execute(status->{
      var current=lock(h);
      metadataAuthority(actor,current,query);
      if(current.termWait()!=null || !h.challenge().equals(current.challenge()) || catalogEpoch(h.tenant(),true)!=epoch)
        throw stale();
      if(h.phase()==Phase.APPROVED) {
        var active=new VisibilityStore(db).published(h.tenant(),h.sourceId(),h.id()).orElseThrow(RowModelArchive::stale);
        if(!"CONFIRMED".equals(current.challengeStatus()) || active.busy() || active.log.has("hidden")
            || active.log.has("confirm") || active.log.has("restoreLimit") || active.current()==null
            || active.current().path("withdrawn").asBoolean(true)) throw stale();
        var field=h.source().at("/projection/header").path(query.ordinal()).asText();
        var leaf=RowModel.index(h.model().at("/plan/leaves"),"field").get(field);
        if(leaf==null || !VisibilityWire.iris(active.current().at("/open/columns")).contains(leaf.at("/target/propertyIri").asText()))
          return MeaningMetadata.local("COLUMN_RESTRICTED");
      }
      return result;
    });
  }

  public ObjectNode row(PrincipalContext actor,Scope scope,JsonNode args) {
    require("ROW_MODEL".equals(args.path("view").textValue()) && RowV2.is(args),"ROW_CONTRACT");
    // A withdrawn publication keeps its verified model for its owner, without the link to the data and with nothing to lock.
    boolean withdrawn=execution!=null && execution.withdrawal(scope.practiceRef()).isPresent();
    var h=head(actor.tenantId(),scope.practiceRef(),false,withdrawn);
    if (!scope.analysisId().equals(h.analysis()) || !Objects.equals(h.batch(),args.path("batchId").textValue())
        || !h.unit().equals(SourceUnitProfiles.Reference.parse(args.path("unitProfileRef")))) throw stale();
    readAuthority(actor,h);
    if (!files.confirmed(h.asset(),h.source().at("/projection/header"))) throw new SecurityException();
    if (!withdrawn) live(h);
    return tx.execute(status->{
      var current=withdrawn?h:lock(h);
      readAuthority(actor,current);
      if (current.phase()==Phase.STALE || current.phase()==Phase.REJECTED) throw stale();
      var csv=continuation(current);
      var out=rowStatus(current.batch(),csv);
      if(referencesEnabled) out.put("referenceReviewPending",!withdrawn && referencePending(current));
      if (current.phase()==Phase.VERIFYING) return out;
      if (current.receipt()==null || !current.pin().get("catalog").equals(current.model().get("catalog"))
          || !current.source().equals(current.model().get("source")) || !RowDraft.basis(current.model()).equals(current.basis()))
        throw stale();
      verifiedRow(out,current.model(),csv.basis(),current.receipt(),
          CodelistPractice.present(current.model())?codelists(current):null);
      rowTotals(current).ifPresent(t->out.set("rowOutcome",t.decision(current).summary));
      if (publishedData && visible(current)!=null) {
        out.put("publishedDataUrl",publishedDataUrl(current));
        CodelistChatProjection.workflow(visibility(current)).properties().forEach(e->out.set(e.getKey(),e.getValue()));
      }
      return out;
    });
  }

  static ObjectNode rowStatus(String batch,CsvContinuation csv) {
    ObjectNode out=JSON.valueToTree(csv.result("VERIFYING"));
    return out.put("analysisId",batch);
  }

  static void verifiedRow(ObjectNode out,JsonNode model,String proposalHash,UUID receipt,JsonNode summaries) {
    out.put("state",model.at("/result/status").asText()).put("evidenceVerified",true)
        .put("verifiedReceiptRef",receipt.toString());
    if (summaries!=null) {
      out.put("revision",model.required("revision").intValue()).put("basisHash",proposalHash);
      out.set("codelistSummaries",CodelistChatProjection.vocabularies(summaries,model));
    } else out.set("model",CodelistChatProjection.csvModel(model,proposalHash));
    out.set("verifiedCatalog",CodelistChatProjection.catalog(model));
    CodelistChatProjection.failedRules(out,model);
  }

  private String publishedDataUrl(Head h) {
    return ThsPublicOrigin.base(origin)+"/trusted-human/published-data/?practice="+h.id();
  }

  @Value("${ouf.onboarding.open-data.enabled:false}") private boolean openData;

  private Map<String,Object> visibility(Head h) {
    var out=new LinkedHashMap<String,Object>();
    if(!visibilityEnabled || !h.eligible()) return out;
    out.put("visibilityUrl",publishedDataUrl(h));
    if(openData) db.sql("""
        select j.journal->'state' from ouf_onboarding.csv_open_data j
        join ouf_onboarding.row_mapping_bundle b on b.bundle_ref=j.journal->'state'->>'bundleRef'
        join ouf_onboarding.csv_execution x on x.publication_id=b.publication_id
        where j.tenant_id=:t and j.source_id=:s and x.practice_id=:p
        """).param("t",h.tenant()).param("s",h.sourceId()).param("p",h.id())
        .query((r,i)->OpenDataWire.summary(parseFile(r.getString(1)),publishedDataUrl(h)))
        .optional().ifPresent(summary->out.put("openData",summary));
    new VisibilityStore(db).published(h.tenant(),h.sourceId(),h.id()).ifPresent(m->{
      var state=m.current();
      if(state!=null && !state.path("withdrawn").asBoolean(true)) {
        var columns=VisibilityWire.iris(state.at("/open/columns"));
        out.put("publicColumns",columns.size());
        VisibilityPlan.publicOrdinals(h.model(),columns).ifPresent(list->out.put("publicColumnOrdinals",list));
      }
      if(m.log.has("notice")) out.put("closedByOther",m.log.at("/notice/at").asText());
    });
    return out;
  }

  private Map<String,Object> visible(Head h) {
    if (h.phase()!=Phase.APPROVED || !"CONFIRMED".equals(h.challengeStatus())) return null;
    // Avoid the preparation/profile checks of progress() for unfinished lots.
    if (!db.sql("select exists(select from ouf_onboarding.csv_execution where practice_id=:p and phase='VISIBLE')")
        .param("p",h.id()).query(Boolean.class).single()) return null;
    var status=new LinkedHashMap<String,Object>();
    status.put("sourceId",h.sourceId());
    execution.progress(h.id(),status);
    return "VISIBLE".equals(status.get("state")) ? status : null;
  }

  public record Published(String sourceId,String canonicalType,String publicationRef,String name,
                          Map<String,String> fields,ObjectNode configuration,List<String> linkedColumns,
                          Map<String,Map<String,String>> byNode,Map<String,List<String>> routes,List<Outside> outside,
                          Map<String,Set<String>> readWithRow) {
    public Published(String sourceId,String canonicalType,String publicationRef,String name,
                     Map<String,String> fields,ObjectNode configuration,List<String> linkedColumns,
                     Map<String,Map<String,String>> byNode,Map<String,List<String>> routes,List<Outside> outside) {
      this(sourceId,canonicalType,publicationRef,name,fields,configuration,linkedColumns,byNode,routes,outside,Map.of());
    }
    public Published(String sourceId,String canonicalType,String publicationRef,String name,
                     Map<String,String> fields,ObjectNode configuration,List<String> linkedColumns,
                     Map<String,Map<String,String>> byNode,Map<String,List<String>> routes) {
      this(sourceId,canonicalType,publicationRef,name,fields,configuration,linkedColumns,byNode,routes,List.of());
    }
    public Published(String sourceId,String canonicalType,String publicationRef,String name,
                     Map<String,String> fields,ObjectNode configuration,List<String> linkedColumns,
                     Map<String,Map<String,String>> byNode) {
      this(sourceId,canonicalType,publicationRef,name,fields,configuration,linkedColumns,byNode,Map.of());
    }
    public Published(String sourceId,String canonicalType,String publicationRef,String name,
                     Map<String,String> fields,ObjectNode configuration,List<String> linkedColumns) {
      this(sourceId,canonicalType,publicationRef,name,fields,configuration,linkedColumns,Map.of());
    }
  }

  /** Why public columns are not read with their row. APPROVED: the approval left the link reserved. */
  public enum Reason { RESERVED, UNLINKED, APPROVED }

  /** The public columns of one linked object that stay out, the reserved ones that keep them out,
   * and whether the row has no public column of its own. */
  public record Outside(String node,List<String> fields,Reason reason,List<String> missing,boolean local) {}

  // By column, not by property: the row and a linked object may share the same property.
  static List<String> linkedColumns(JsonNode model) {
    var linked=new ArrayList<String>();
    for (var leaf:model.at("/plan/leaves")) {
      String node=leaf.at("/target/node").asText("");
      String iri=leaf.at("/target/propertyIri").asText("");
      if ("INCLUDE".equals(leaf.path("action").textValue()) && "OPEN".equals(leaf.path("dataAccessLabel").textValue())
          && !node.isBlank() && !"record".equals(node) && !iri.isBlank() && !RowLocalKey.technical(leaf))
        linked.add(leaf.required("field").asText());
    }
    return List.copyOf(linked);
  }

  // Direct HUMAN read. The analysis mandate belongs to the delegated MCP path.
  public Published published(PrincipalContext actor,UUID practice) {
    if (!publishedData || actor.actorType()!=PrincipalContext.ActorType.HUMAN) throw new SecurityException();
    var h=head(actor.tenantId(),practice,false);
    h.owner(actor);
    authorize(actor,READ,h.sourceId(),"READ");
    var status=visible(h);
    if (status==null) throw new SecurityException();
    var fields=new LinkedHashMap<String,String>();
    var byNode=new LinkedHashMap<String,Map<String,String>>();
    for (var leaf:h.model().at("/plan/leaves")) {
      String iri=leaf.at("/target/propertyIri").asText("");
      if ("INCLUDE".equals(leaf.path("action").asText()) && !iri.isBlank() && !RowLocalKey.technical(leaf)) {
        String node=leaf.at("/target/node").asText();
        if (linksChoice && !"dataset".equals(node))
          byNode.computeIfAbsent(node,key->new LinkedHashMap<>()).putIfAbsent(iri,leaf.required("field").asText());
        if ("record".equals(node)) fields.put(iri,leaf.required("field").asText());
        else fields.putIfAbsent(iri,leaf.required("field").asText());
      }
    }
    var name=Objects.toString(files.asset(h.asset()).get("display_name"),"File CSV");
    ManagedFileService.validateFileName(name);
    boolean links=linksChoice && RowV2.columnPolicy(h.model()), confirmed=links && approvedLinks(h);
    var model=h.model();
    Set<String> publicLinks=null;
    if(h.eligible()) {
      var m=new VisibilityStore(db).read(h.tenant(),h.sourceId(),false).orElse(null);
      if(m!=null && m.current()!=null) {
        model=VisibilityPlan.projected(model,VisibilityWire.iris(m.current().at("/open/columns")));
        publicLinks=VisibilityWire.iris(m.current().at("/open/links"));
      }
    }
    return new Published(h.sourceId(),(String)status.get("canonicalType"),(String)status.get("publicationRef"),
        name,Map.copyOf(fields),h.terms(),linkedColumns(model),byNode,routes(model),
        links?RowCsvLinks.outside(model,confirmed,publicLinks):List.of(),links?RowCsvLinks.readWithRow(model,confirmed,publicLinks):Map.of());
  }

  // The properties that lead from the row to each linked object, in order.
  static Map<String,List<String>> routes(JsonNode model) {
    var nodes=new HashMap<String,JsonNode>();
    for (var node:model.at("/plan/nodes")) nodes.put(node.path("id").asText(),node);
    var routes=new HashMap<String,List<String>>();
    for (String id:nodes.keySet()) {
      var steps=new ArrayDeque<String>();
      var seen=new HashSet<String>();
      for (var node=nodes.get(id);node!=null && seen.add(node.path("id").asText());node=nodes.get(node.path("parent").asText())) {
        var path=node.path("path");
        for (int i=path.size();i-->0;) steps.addFirst(path.get(i).path("propertyIri").asText());
      }
      routes.put(id,List.copyOf(steps));
    }
    return routes;
  }

  public ObjectNode reconcile(PrincipalContext actor,JsonNode args) {
    delegated(actor);
    var intent=RowIntent.query(args);
    require("PROPOSE".equals(intent.operation()),"ROW_ARGUMENTS");
    var analysis=uuid(args.get("analysisId"));
    var id=db.sql("""
        select practice_id from ouf_onboarding.row_csv_binding
        where tenant_id=:t and issuer=:i and subject_id=:s and batch_id=:b and analysis_id=:a
        """).param("t",actor.tenantId()).param("i",actor.issuer()).param("s",actor.subjectId())
        .param("b",intent.batch()).param("a",analysis).query(UUID.class).optional().orElse(null);
    var requested=args.has("practiceRef")?uuid(args.get("practiceRef")):null;
    if (id!=null && requested!=null && !id.equals(requested)) throw new SecurityException();
    if (id==null) {
      // The first proposal creates this binding. Without it, and without the caller's own command key,
      // the command never arrived: that is a fact, not a refusal. The caller sends the same command again.
      boolean known=db.sql("""
          select exists(select from ouf_onboarding.csv_revision
          where tenant_id=:t and issuer=:i and subject_id=:s and command_key=:key)
          """).param("t",actor.tenantId()).param("i",actor.issuer()).param("s",actor.subjectId())
          .param("key",intent.command()).query(Boolean.class).single();
      if (known) throw new SecurityException();
      // Legacy requests without a binding or selector cannot identify a practice.
      if (requested==null) return reconciliation(intent.digest(),null);
      var draft=head(actor.tenantId(),requested,false);
      draft.owner(actor);
      authorize(actor,READ,draft.sourceId(),"READ");
      if (draft.batch()!=null || draft.phase()!=Phase.DRAFT || draft.pin()==null) throw stale();
      mandate(draft,intent.batch(),false);
      return reconciliation(intent.digest(),continuation(draft));
    }
    var h=head(actor.tenantId(),id,false);
    readAuthority(actor,h);
    // With offers a new catalog is followed by an automatic check, it does not undo the command.
    if (h.meaning()==null) live(h);
    return tx.execute(status->{
      var current=lock(h);
      readAuthority(actor,current);
      if(discoveryOffersEnabled && requested!=null) {
        var receipt=CsvDiscoveryOffers.lookup(db,actor,id,intent);
        if(receipt!=null) return receipt;
      }
      var csv=continuation(current);
      record Revision(UUID practice,int number,int pin,int version,String hash) {}
      var revision=db.sql("""
          select practice_id,revision,pin_version,expected_version,request_hash from ouf_onboarding.csv_revision
          where tenant_id=:t and issuer=:i and subject_id=:s and command_key=:key
          """).param("t",h.tenant()).param("i",h.issuer()).param("s",h.subject()).param("key",intent.command())
          .query((r,i)->new Revision(r.getObject(1,UUID.class),r.getInt(2),r.getInt(3),r.getInt(4),r.getString(5)))
          .optional().orElse(null);
      if(revision==null) {
        // A normal basis cannot be proposed during review. A scoped V2 caller
        // needs explicit absence in both journals before resending an uncertain POST.
        if(discoveryOffersEnabled && requested!=null && current.phase()==Phase.IN_REVIEW && !current.withdrawn()
            && !current.expired() && "CREATED".equals(current.challengeStatus()) && db.sql("""
                select exists(select from ouf_onboarding.csv_discovery_eligibility
                  where challenge_id=:c and state='ALLOWED')
                """).param("c",current.challenge()).query(Boolean.class).single()) return CsvDiscoveryOffers.unknown(intent);
        return reconciliation(intent.digest(),csv);
      }
      if (!id.equals(revision.practice()) || !intent.digest().equals(revision.hash()))
        throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
      // An automatic check of the same proposal opens a later revision with the same origin. The command stays the caller's.
      boolean continued=current.continues(revision.number());
      if (current.phase()==Phase.REJECTED
          || !continued && (current.pinVersion()!=revision.pin() || current.revision()!=revision.number())) throw stale();
      boolean pending=continued || current.receipt()==null;
      return reconciled(intent.digest(),csv,revision.version()+(pending?0:1),
          pending?"VERIFYING":current.model().at("/result/status").asText());
    });
  }

  static ObjectNode reconciliation(String digest,CsvContinuation csv) {
    ObjectNode out=csv==null?JSON.createObjectNode():JSON.valueToTree(csv.result("UNKNOWN"));
    out.put("requestHash",digest).put("status","UNKNOWN").put("terminal",false);
    out.set("next",JSON.valueToTree(SourceApiNext.blocked("CSV_COMMAND_UNKNOWN","AGENT",List.of(),
        "Verifica la richiesta originale con la stessa chiave e la stessa impronta. Non avviare un nuovo comando.")));
    return out;
  }

  static ObjectNode reconciled(String requestHash,CsvContinuation csv,int version,String state) {
    ObjectNode out=JSON.valueToTree(csv.result(state));
    out.put("requestHash",requestHash);
    return out.put("status","SUCCEEDED").put("version",version);
  }

  // Only failures before saveRevision can invite a corrected proposal.
  public static final class InvalidPlan extends IllegalArgumentException {
    private final String message;
    private final ObjectNode rowOutcome;
    public InvalidPlan(String code) { this(code,null,null); }
    public InvalidPlan(String code,String message,ObjectNode rowOutcome) {
      super(code);
      this.message=message;
      this.rowOutcome=rowOutcome;
    }
    /** The question of the instruction, and its numbers, for who has to ask it. */
    public Optional<ObjectNode> rowOutcome() { return Optional.ofNullable(rowOutcome); }
    /** What the agent has to do, when the code alone does not say it. */
    public Optional<String> instruction() { return Optional.ofNullable(message); }
  }

  public Map<String,Object> propose(Supplier<PrincipalContext> caller,Scope scope,int expected,JsonNode args) {
    if(args.has("targetStop")) return stopTargets(caller,scope,expected,args);
    var p=caller.get();
    String batch=args.get("batchId").textValue(),digest=RowIntent.original("PROPOSE",args).digest();
    var key=uuid(args.get("commandKey"));
    require(batch!=null && batch.matches("[a-f0-9]{64}") && expected>0,"ROW_ARGUMENTS");
    var h=head(p.tenantId(),scope.practiceRef(),false);
    proposalAuthority(p,h,batch);
    if(discoveryOffersEnabled && CsvDiscoveryOffers.lookup(db,p,h.id(),RowIntent.original("PROPOSE",args))!=null)
      throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
    if (args.has("meaningOffers") && (!h.meaningEnabled() || !h.eligible())) throw invalidOffers();
    if (h.proofs()!=null)
      RowCsvReaderBinding.check(args,h.id(),h.batch(),h.analysis(),h.readerRevision());
    else require(!args.has("expectedRevision"),"ROW_ARGUMENTS");
    boolean controlled=RowV2.columnPolicy(args.path("basis"));
    if (!controlled || !h.eligible()) throw new SecurityException();
    // Reject an attempted opening before any vocabulary lookup, including joint proposals.
    RowV2.csvAccess(args.required("basis"),true);
    live(h);
    var existing=db.sql("""
        select request_hash from ouf_onboarding.csv_revision
        where tenant_id=:t and issuer=:i and subject_id=:s and command_key=:k
        """).param("t",h.tenant()).param("i",h.issuer()).param("s",h.subject()).param("k",key).query(String.class).optional();
    if (existing.isPresent()) {
      if (!existing.get().equals(digest)) throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
      if (h.meaning()!=null && h.continues(h.meaning().origin()) && h.phase()!=Phase.REJECTED && db.sql("""
          select exists(select from ouf_onboarding.csv_revision where practice_id=:p and revision=:r and command_key=:k)
          """).param("p",h.id()).param("r",h.meaning().origin()).param("k",key).query(Boolean.class).single()) return recorded(h);
      if (h.version()==expected+2 && h.receipt()!=null) return result(h);
      if (h.version()==expected+2 && h.refusal()!=null) return recorded(h);
      if (h.version()!=expected+1 || h.phase()!=Phase.VERIFYING) throw stale();
      return result(h);
    }
    if (h.version()!=expected || h.phase()==Phase.IN_REVIEW) throw stale();
    h.phase().check(Phase.VERIFYING);
    var prior=h.model()!=null?h.model():h.basis();
    require(prior==null ? !h.eligible() || controlled : controlled==RowV2.columnPolicy(prior),"ACCESS_POLICY_REQUIRED");
    boolean enabled=localKeyEnabled() && h.eligible();
    require(args.path("basis").isObject(),"ROW_ARGUMENTS");
    ObjectNode proposed=args.required("basis").deepCopy();
    if (h.meaning()!=null && !args.has("meaningOffers")) throw invalidOffers();
    if (!files.confirmed(h.asset(),h.source().at("/projection/header"))) throw new SecurityException();
    var targets=requestedTargets(h);
    var offerPlan=offers(h,proposed,args.get("meaningOffers"));
    if(targets.isPresent()) {
      var requested=targets.get();
      if(!requested.required("requestId").equals(args.get("commandKey"))) throw stale();
      checkTargets(requested,offerPlan,h.pin().get("catalog"),h.meaning().offers().get("rowClassRef").asText());
      offerPlan=targetPlan(h.meaning(),offerPlan,requested,()->snapshot(h).choices(),o->offers(h,proposed,o));
    }
    final var checkedOffers=offerPlan;
    RowCsvReaderBinding.restore(proposed,h.source(),h.proofs());
    if (h.selection()==null) require(!CodelistPractice.present(proposed),"CODELIST_PIN");
    if (h.meaning()!=null) CodelistPractice.previousHash(proposed,prior,hash(h.meaning().basis()));
    else if (prior!=null) CodelistPractice.previousHash(proposed,prior,proposalHash(h));
    if (rowNumbersEnabled(h)) try { RowCsvNumbers.check(proposed); }
    catch (IllegalArgumentException invalid) { throw new InvalidPlan(invalid.getMessage()); }
    var receipts=JSON.createArrayNode();
    boolean joint=h.selection()!=null;
    var saved=joint?CodelistCsvV2.proposals(proposed):null;
    boolean noCodes=joint && saved.isEmpty();
    boolean withdraw=noCodes && offerPlan==null;
    byte[] file=null; // Read once, for the vocabularies and for the plan.
    boolean judged=false;
    var choices=choices(h,proposed); // A key that the plan no longer has takes its answer with it.
    if (withdraw) require(h.phase()==Phase.DRAFT && h.revision()==0,"CODELIST_PIN");
    if (joint?!noCodes:CodelistPractice.proposed(proposed)) {
      if (h.selection()==null) CodelistPractice.requireProfile(h.pin());
      require(codes(h) && h.source().equals(proposed.get("source"))
          && h.tenant().equals(proposed.path("tenant").asText()) && h.pin().get("catalog").equals(proposed.get("catalog"))
          && scope.analysisId().toString().equals(proposed.path("analysisId").asText())
          && proposed.path("revision").asInt()==h.revision()+1,"CODELIST_PIN");
      for (var leaf:proposed.at("/plan/leaves")) require(!leaf.has("valueMapRef"),"CODELIST_PIN");
      if (controlled) RowV2.csvAccess(proposed,true);
      // The answer to this same command was lost: nothing it depends on has changed since.
      var answered=vocabularyRefusal(h).filter(r->digest.equals(r.request()) && CodelistCsvV2.unrecognized(r.summary()));
      if (answered.isPresent()) throw new CodelistPractice.Abstention(answered.get().summary()).forPractice(continuation(h));
      file=storage.getObject().get(h.staging());
      var read=RowCsv.freeze(proposed,file,choices);
      judge(h,digest,proposed,read.rows(),choices);
      judged=true;
      var frozen=RowCsvRows.entering(proposed.get("plan"),read.columns(),read.asset().get("rowGroups"));
      // Semantic reads the pin before the revision exists. Each attempt holds its own
      // short authority: a refused one cannot stop another, and a crash leaves it to expire.
      var token=UUID.randomUUID();
      tx.executeWithoutResult(status->{
        var current=lock(h);
        proposalAuthority(caller.get(),current,batch);
        if (current.batch()!=null) {
          if (!batch.equals(current.batch()) || !scope.analysisId().equals(current.analysis())) throw stale();
          return;
        }
        db.sql("""
            delete from ouf_onboarding.csv_pending_verification
            where practice_id=:p and (draft_version<>:v or expires_at<=clock_timestamp())
            """).param("p",h.id()).param("v",h.version()).update();
        db.sql("""
            insert into ouf_onboarding.csv_pending_verification
              (practice_id,draft_version,batch_id,analysis_id,token,expires_at)
            values(:p,:v,:b,:a,:token,clock_timestamp()+interval '15 minutes')
            """).param("p",h.id()).param("v",h.version()).param("b",batch)
            .param("a",scope.analysisId()).param("token",token).update();
      });
      try {
        receipts.addAll(CodelistPractice.verifyCsv(proposed,h.pin(),frozen,semantic,
            ()->tx.executeWithoutResult(status->{
              proposalAuthority(caller.get(),lock(h),batch);
              if (h.batch()==null && !db.sql("""
                  select exists(select from ouf_onboarding.csv_pending_verification
                    where practice_id=:p and token=:token and expires_at>clock_timestamp())
                  """).param("p",h.id()).param("token",token).query(Boolean.class).single()) throw stale();
            }),h.readers()));
      } catch (CodelistPractice.Abstention refusal) {
        var counts=RowCsvRows.counts(proposed.get("plan"),read.asset().get("rowGroups"));
        if (!joint) for (var one:refusal.all) RowCsvRows.onlyEntering(one,counts.rows()-counts.entered(),null);
        else for (var one:refusal.all) {
          var entry=saved.get(one.path("field").asText());
          if (entry!=null) RowCsvRows.onlyEntering(one,counts.rows()-counts.entered(),
              RowCsvRows.nullTuple(entry.required("proposal"),frozen,proposed.get("plan"),read.asset().get("rowGroups")));
        }
        saveRefusal(h,digest,hash(args.required("basis")),refusal);
        throw refusal.forPractice(continuation(h));
      } catch (DomainFailure refused) {
        if (!"CODELIST_EXCHANGE_REJECTED".equals(refused.code())) throw refused;
        // Nothing was recorded. The same command starts again, unless a code says what to correct.
        var verdict=RowRefusal.of(refused,archive.withdrawn(h.tenant(),h.subject(),batch));
        LOG.warn("CSV_PROPOSAL_REFUSED outcome={} cause={}",verdict.outcome(),verdict.code());
        switch (verdict.outcome()) {
          case CORRECT, REVERIFY -> throw new InvalidPlan(verdict.code());
          case WAIT -> throw RowRefusal.waiting();
          case CLOSED -> throw refused;
        }
      } finally {
        if (h.batch()==null) db.sql("""
            delete from ouf_onboarding.csv_pending_verification where practice_id=:p and token=:token
            """).param("p",h.id()).param("token",token).update();
      }
    }
    boolean local=enabled && RowLocalKey.present(proposed);
    if (!local && receipts.isEmpty()) RowCodelist.requireClassification(proposed,h.pin());
    ObjectNode basis;
    try {
      basis=RowDraft.first(scope.analysisId(),h.pin(),h.source(),proposed,prior,enabled);
      if (h.proofs()!=null) RowDraft.readers(basis,h.proofs());
    } catch (IllegalArgumentException invalid) {
      if (local && Set.of(RowLocalKey.INVALID,RowLocalKey.USAGE,"CSV_RECORD_PROPERTY_REQUIRED")
          .contains(String.valueOf(invalid.getMessage()))) throw new InvalidPlan(invalid.getMessage());
      throw invalid;
    }
    if (local && receipts.isEmpty()) RowCodelist.requireClassification(basis,h.pin());
    var change=basis.at("/plan/change");
    require(targets.isPresent() || (h.phase()==Phase.CHANGES_REQUESTED)==!change.isMissingNode(),"CHANGE_NOT_REQUESTED");
    if (targets.isPresent()) {
      var requested=targets.get();
      require(requested.path("originRevision").asInt()==h.revision()
          && hash(h.meaning().basis()).substring(7).equals(requested.path("originBasisHash").asText()),RowCsvTermPlan.CONTEXT);
    }
    if (h.phase()==Phase.CHANGES_REQUESTED && !change.isMissingNode()) {
      require(!"ATTESTED".equals(change.path("kind").asText()),"ROW_AUTHORITY_REQUIRED");
      for (var note:feedback(h.challenge())) {
        if ("FIELD".equals(note.get("section").asText()))
          require(RowModel.strings(change.get("recheck")).contains(note.get("target").asText()),"RECHECK_DEPENDENCIES");
        else require(RowModel.strings(change.get("recheck")).equals(RowModel.strings(h.source().at("/projection/header"))),
            "RECHECK_DEPENDENCIES");
      }
    }
    var warnings=controlled?JSON.createObjectNode():null;
    if (file==null) file=storage.getObject().get(h.staging());
    var rows=new RowCsvRows[1];
    var reading=RowCsvReading.of(basis,file,choices,warnings,h.proofs(),read->rows[0]=read);
    if (!judged) judge(h,digest,basis,rows[0],choices);
    var columns=reading.frozen().columns();
    var evidence=reading.digest();
    RowCodelist.verifyDraft(basis,h.pin(),new RowSemantic.Release(h.pin().get("catalog"),h.pin().get("generation")),columns,semantic,
        ()->tx.executeWithoutResult(status->proposalAuthority(caller.get(),lock(h),batch)));
    live(h);
    var pending=tx.execute(status->{
      var current=lock(h);
      proposalAuthority(caller.get(),current,batch);
      if (!choices(h,proposed).equals(choices)) throw stale(); // Another answer has arrived while the file was being read.
      bind(current,batch,scope.analysisId());
      int version=h.pinVersion();
      if (withdraw) {
        // Removing the last proposal is an explicit new draft intent. Retain the immutable opening and old pin.
        var plain=h.pin().deepCopy().put("version",++version);
        plain.remove(List.of("extensions","sourceCurrent","observedDate","confirmedDateField"));
        savePin(h.id(),plain,new RowSemantic.Release(plain.get("catalog"),plain.get("generation")));
        db.sql("insert into ouf_onboarding.csv_codelist_revocation(practice_id,pin_version) values(:p,:v)")
            .param("p",h.id()).param("v",version).update();
      }
      saveRevision(h,key,digest,basis,evidence,warnings,version,h.readerRevision(),
          hash(args.required("basis")),withdraw?null:saved,checkedOffers);
      if (!choices.equals(h.choices())) saveChoices(h,null,key,digest,choices);
      if (!receipts.isEmpty()) CodelistReview.saveCsv(db,basis,receipts,h.version()+1,h.pin());
      advance(current.id(),current,Phase.VERIFYING,null,withdraw);
      if (!withdraw && CodelistProfiles.third(h.selection())) return recovery.enqueueThird(h.tenant(),h.id(),h.revision()+1);
      return recovery.enqueue(h.tenant(),h.id(),h.revision()+1);
    });
    readings.keep(readingKey(h,h.revision()+1,h.version()+1,hash(basis),evidence),reading);
    // The fallback belongs to the revision just committed. A callback can already have advanced the head.
    var verifying=CsvContinuation.of(h.id(),h.source(),h.version()+1,pending.revision(),
        hash(args.required("basis")),null,null).result(Phase.VERIFYING.name());
    if (!immediateAssessments.tryAcquire()) {
      recovery.missedDispatch(pending.lease());
      return verifying;
    }
    return awaitAssessment(()->{
      try { return assess(caller,pending); }
      finally { immediateAssessments.release(); }
    },verifying);
  }

  static Map<String,Object> awaitAssessment(Supplier<Map<String,Object>> assessment,Map<String,Object> verifying) {
    var work=new FutureTask<>(assessment::get);
    long until=System.nanoTime()+CsvResponseTime.assessmentWait();
    Thread.ofVirtual().name("csv-assessment").start(work);
    try {
      return work.get(until-System.nanoTime(),TimeUnit.NANOSECONDS);
    } catch (ExecutionException failed) {
      throw CsvResponseTime.propagate(failed);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      return verifying;
    } catch (TimeoutException pending) {
      // Only the wait expires. The original lease owns dispatch, callback reconciliation and retry.
      return verifying;
    }
  }

  // DRAFT, CHANGES_REQUESTED, BLOCKED or STALE stay where they are: nothing is recorded but why the proposal went back.
  // A better key or an optional link is suggested once per practice. The same command always gets the same answer.
  private void judge(Head h,String request,ObjectNode basis,RowCsvRows rows,RowCsvChoices choices) {
    var better=new ArrayList<RowCsvRows.Better>();
    var found=rows.better();
    if (!found.isEmpty()) tx.executeWithoutResult(status->{
      if (lock(h).version()!=h.version()) throw stale();
      for (var one:found) {
        db.sql("""
            insert into ouf_onboarding.csv_row_return(practice_id,code,request_hash) values(:p,:code,:h) on conflict do nothing
            """).param("p",h.id()).param("code",one.code()).param("h",request).update();
        if (db.sql("select request_hash from ouf_onboarding.csv_row_return where practice_id=:p and code=:code")
            .param("p",h.id()).param("code",one.code()).query(String.class).single().equals(request)) better.add(one);
      }
    });
    var counts=RowCsvRows.counts(basis.get("plan"),rows.outcome());
    if (!better.isEmpty()) throw betterKey(continuation(h),basis,counts,better);
    if (counts.entered()>0) return;
    require(counts.held()>0,"NO_RECORD_GROUP");
    var told=RowCsvRowOutcome.of(basis.get("plan"),rows);
    tx.executeWithoutResult(status->{
      if (lock(h).version()!=h.version() || !choices(h,basis).equals(choices)) throw stale();
      saveRowRefusal(h,h.version(),request,basis,told,choices,JSON.createObjectNode());
    });
    throw allHeld(origin,continuation(h),basis,told);
  }

  private void saveRowRefusal(Head h,int version,String request,JsonNode basis,JsonNode told,RowCsvChoices choices,ObjectNode versions) {
    db.sql("""
        insert into ouf_onboarding.csv_row_refusal as r(practice_id,draft_version,request_hash,basis,outcome,answer,versions)
        values(:p,:v,:h,:basis,:outcome,:answer,:versions)
        on conflict(practice_id) do update set draft_version=excluded.draft_version,request_hash=excluded.request_hash,
          basis=excluded.basis,outcome=excluded.outcome,recorded_at=clock_timestamp(),
          versions=case when r.draft_version=excluded.draft_version then r.versions else excluded.versions end,
          answer=excluded.answer
        """).param("p",h.id()).param("v",version).param("h",request).param("basis",canonical(basis))
        .param("answer",canonical(choices.json())).param("versions",canonical(versions)).param("outcome",canonical(told)).update();
  }

  static InvalidPlan betterKey(CsvContinuation csv,JsonNode basis,RowCsvRows.Counts counts,List<RowCsvRows.Better> better) {
    var told=RowCsvRowOutcome.of(counts,better.stream().map(RowCsvRows.Better::question).toList(),better.size());
    return new InvalidPlan(better.getFirst().code(),
        better.stream().map(RowCsvRows.Better::message).collect(java.util.stream.Collectors.joining(" ")),
        new RowCsvRowOutcome.Decision(basis,told,null,csv));
  }

  static DomainFailure allHeld(String origin,CsvContinuation csv,JsonNode basis,ObjectNode told) {
    String url=ThsPublicOrigin.base(origin)+"/trusted-human/onboarding/?practice="+csv.practice();
    return allHeld(url,new RowCsvRowOutcome.Decision(basis,told,url,csv));
  }

  private static DomainFailure allHeld(String url,ObjectNode rowOutcome) {
    var known=new LinkedHashMap<String,Object>(Map.of("reviewUrl",url));
    if (rowOutcome!=null) known.put(RowCsvRowOutcome.FIELD,rowOutcome);
    return new DomainFailure(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,RowCsvRows.ALL,RowCsvRows.ALL,known);
  }

  private record Refused(ObjectNode basis,RowCsvChoices answer,ObjectNode outcome,ObjectNode versions) {}

  /** The last proposal without any row that can enter, as long as the practice has not gone on. */
  private Optional<Refused> refusedRows(Head h) {
    return db.sql("select basis,answer,outcome,versions from ouf_onboarding.csv_row_refusal where practice_id=:p and draft_version=:v")
        .param("p",h.id()).param("v",h.version()).query((r,i)->new Refused(document(r.getString(1)),
            RowCsvChoices.document(r.getString(2)),document(r.getString(3)),document(r.getString(4)))).optional();
  }

  /** Those in force for this plan, with what the person has answered since the last revision. */
  private RowCsvChoices choices(Head h,JsonNode basis) {
    return refusedRows(h).map(Refused::answer).orElse(h.choices()).of(basis);
  }

  private Map<String,Object> replayAnswer(Head h,UUID key,String digest) {
    return db.sql("""
        select request_hash,state,entered from ouf_onboarding.csv_row_answer_command
        where practice_id=:p and command_key=:k
        """).param("p",h.id()).param("k",key).query((r,i)->{
          RowCsvAccess.sameIntent(digest,r.getString(1));
          return Map.<String,Object>of("state",r.getString(2),"entered",r.getInt(3));
        }).optional().orElse(null);
  }

  private Map<String,Object> recordAnswer(Head h,UUID key,String digest,String state,int entered) {
    db.sql("""
        insert into ouf_onboarding.csv_row_answer_command(practice_id,command_key,request_hash,state,entered)
        values(:p,:k,:d,:s,:n)
        """).param("p",h.id()).param("k",key).param("d",digest).param("s",state).param("n",entered).update();
    return Map.of("state",state,"entered",entered);
  }

  private static RowCsvChoices mergeAnswer(Refused refused,RowCsvChoices.Command cmd) {
    var keys=new HashSet<>(refused.answer().guaranteed());
    keys.removeAll(cmd.versions().keySet());
    keys.addAll(cmd.choices().guaranteed());
    return new RowCsvChoices(refused.answer().notRecords(),keys);
  }

  /** Read the file outside the transaction. Merge only the questions sent, under the same lock as a proposal. */
  Map<String,Object> answerRows(PrincipalContext actor,UUID id,RowCsvChoices.Command cmd) {
    if (!mcp.isBlank() && mcp.equals(actor.servicePrincipalId())) throw new SecurityException();
    var h=reviewer(actor,id);
    var expected=JSON.createObjectNode();
    cmd.versions().forEach((key,v)->expected.put(hash(JSON.valueToTree(key)),v));
    var digest=hash(JSON.createArrayNode().add(id.toString()).add(cmd.configurationHash()).add(cmd.expectedVersion())
        .add(cmd.choices().json()).add(expected));
    var prior=replayAnswer(h,cmd.key(),digest);
    if (prior!=null) return prior;
    var initial=refusedRows(h).orElseThrow(RowCsvPractice::staleCard);
    if (cmd.expectedVersion()!=h.version() || !cmd.configurationHash().equals(hash(initial.basis()))) throw staleCard();
    if (expected.isEmpty() || !cmd.choices().notRecords().isEmpty() || !RowCsvChoices.keys(initial.basis()).containsAll(cmd.versions().keySet())
        || !cmd.versions().keySet().containsAll(cmd.choices().guaranteed()))
      throw new DomainFailure(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,RowCsvChoices.INVALID,RowCsvChoices.INVALID);
    return readFile(h,bytes->{
      var proposed=mergeAnswer(initial,cmd);
      var counted=answerOutcome(h,initial.basis(),bytes,proposed);
      return tx.execute(status->saveAnswer(actor,h,cmd,digest,expected,proposed,counted,bytes));
    });
  }

  private void checkAnswer(Head h,JsonNode basis,RowCsv.Frozen frozen) {
    try {
      requireKeys(h,basis);
      RowCsv.keys(basis,frozen,localKeyEnabled());
    } catch (IllegalArgumentException refused) {
      throw new DomainFailure(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,RowCsvChoices.INVALID,refused.getMessage());
    }
  }

  private ObjectNode answerOutcome(Head h,JsonNode basis,byte[] bytes,RowCsvChoices choices) {
    var frozen=RowCsv.freeze(basis,bytes,choices);
    var outcome=RowCsvRowOutcome.of(basis.get("plan"),frozen.rows());
    if (outcome.get("entered").intValue()>0) checkAnswer(h,basis,frozen);
    return outcome;
  }

  private Map<String,Object> saveAnswer(PrincipalContext actor,Head h,RowCsvChoices.Command cmd,String digest,
      ObjectNode expected,RowCsvChoices proposed,ObjectNode counted,byte[] bytes) {
    var now=head(h.tenant(),h.id(),true);
    now.owner(actor);
    var replay=replayAnswer(now,cmd.key(),digest);
    if (replay!=null) return replay;
    var refused=refusedRows(now).orElseThrow(RowCsvPractice::staleCard);
    var basis=refused.basis();
    if (now.version()!=h.version() || !cmd.configurationHash().equals(hash(basis))) throw staleCard();
    var versions=refused.versions();
    var previous=canonical(versions);
    expected.properties().forEach(entry->{
      int v=entry.getValue().intValue();
      if (versions.path(entry.getKey()).asInt()!=v) throw staleCard();
      versions.put(entry.getKey(),Math.incrementExact(v));
    });
    var choices=mergeAnswer(refused,cmd);
    // Only a concurrent answer on another key can require a second count.
    var told=choices.equals(proposed)?counted:answerOutcome(now,basis,bytes,choices);
    if (db.sql("""
        update ouf_onboarding.csv_row_refusal set answer=:answer,outcome=:outcome,versions=:next
        where practice_id=:p and draft_version=:v and basis=:basis and versions=:previous
        """).param("answer",canonical(choices.json())).param("outcome",canonical(told)).param("p",h.id())
        .param("next",canonical(versions)).param("previous",previous)
        .param("v",h.version()).param("basis",canonical(basis)).update()!=1) throw staleCard();
    return recordAnswer(now,cmd.key(),digest,"ANSWERED",told.get("entered").intValue());
  }

  /**
   * One row for each revision that a choice opened. The latest one is in force. No challenge: the plan has changed key,
   * or the person has answered when there was no card.
   */
  private void saveChoices(Head h,UUID challenge,UUID key,String request,RowCsvChoices choices) {
    if (db.sql("""
        insert into ouf_onboarding.csv_row_choice(practice_id,revision,challenge_id,tenant_id,issuer,subject_id,command_key,
          request_hash,choices) values(:p,:r,:c,:t,:i,:s,:k,:h,:choices) on conflict do nothing
        """).param("p",h.id()).param("r",h.revision()+1).param("c",challenge,java.sql.Types.OTHER).param("t",h.tenant())
        .param("i",h.issuer()).param("s",h.subject()).param("k",key).param("h",request)
        .param("choices",canonical(choices.json())).update()!=1) throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
  }

  /**
   * What the person says about the rows. IN_REVIEW -> VERIFYING with the same plan: the vocabularies count again the
   * rows that enter, and a new card shows the new doubts. After the approval there is no way back to this state.
   */
  Map<String,Object> rows(PrincipalContext actor,UUID challenge,UUID id,RowCsvChoices.Command cmd) {
    if (!cmd.versions().isEmpty()) throw staleCard();
    var before=reviewOwner(actor,id);
    if (before.meaning()==null) throw stale();
    var digest=hash(JSON.createArrayNode().add(id.toString()).add(challenge.toString()).add(cmd.configurationHash())
        .add(cmd.expectedVersion()).add(cmd.key().toString()).add(cmd.choices().json()));
    var replay=replaySelection(before,cmd,digest);
    if (replay!=null) return replay;
    if (renewable(before)) throw replaced(replaceExpired(before));
    if (!challenge.equals(before.challenge()) || before.phase()!=Phase.IN_REVIEW) throw stale();
    RowCsvAccess.current(cmd,before.version(),configuration(before));
    if (cmd.choices().equals(before.choices())) return accessResponse(before);
    long epoch=catalogEpoch(before.tenant(),false);
    var plan=before.meaning();
    var wire=RowCsvMeanings.provisional(meanings.standing(id,before.revision(),plan),plan.offers(),before.revision()+1);
    var next=wire.deepCopy();
    next.set("source",before.source());
    RowCsvReaderBinding.complete(next,before.proofs());
    RowCsvAccess.useCatalog(next,before.pin().get("catalog"));
    var warnings=JSON.createObjectNode();
    RowCsv.Frozen frozen;
    try {
      require(cmd.choices().of(next).equals(cmd.choices()),RowCsvChoices.INVALID);
      frozen=RowCsv.freeze(next,storage.getObject().get(before.staging()),cmd.choices(),warnings,
          before.proofs()!=null,before.proofs()==null?null:before.proofs().rule());
    } catch (IllegalArgumentException invalid) {
      if (!RowCsvChoices.INVALID.equals(invalid.getMessage())) throw invalid;
      throw new DomainFailure(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,RowCsvChoices.INVALID,RowCsvChoices.INVALID);
    }
    if (RowCsvRows.counts(next.get("plan"),frozen.asset().get("rowGroups")).entered()==0) {
      if (cmd.choices().guaranteed().containsAll(before.choices().guaranteed())) throw allHeld(reviewUrl(before),null);
      var told=RowCsvRowOutcome.of(next.get("plan"),frozen.rows());
      var versions=JSON.createObjectNode();
      for (var key:before.choices().guaranteed()) versions.put(hash(JSON.valueToTree(key)),1);
      return selection(actor,challenge,before,cmd,digest,h->{
        invalidateSelection(h,cmd,epoch);
        advance(h,Phase.DRAFT);
        saveRowRefusal(h,h.version()+1,digest,next,told,cmd.choices(),versions);
        return recordAnswer(h,cmd.key(),digest,"REFUSED",0);
      });
    }
    checkAnswer(before,next,frozen);
    var evidence=hash(frozen.columns());
    return selection(actor,challenge,before,cmd,digest,h->{
      invalidateSelection(h,cmd,epoch);
      saveRevision(h,cmd.key(),digest,next,evidence,warnings,h.pinVersion(),h.readerRevision(),hash(wire),
          h.selection()==null?null:CodelistCsvV2.proposals(next),plan.revision(wire));
      saveChoices(h,challenge,cmd.key(),digest,cmd.choices());
      return queueSelection(h,false);
    });
  }

  private record VocabularyRefusal(int revision,String request,String basis,List<Integer> columns,ObjectNode summary) {}

  private void saveRefusal(Head h,String request,String basis,CodelistPractice.Abstention refusal) {
    var fields=new HashSet<String>();
    for (var summary:refusal.all) if (CodelistCsvV2.unrecognized(summary)) fields.add(summary.get("field").textValue());
    var header=h.source().at("/projection/header");
    var ordinals=new ArrayList<Integer>();
    for (int i=0;i<header.size();i++) if (fields.contains(header.get(i).textValue())) ordinals.add(i);
    if (ordinals.isEmpty()) return;
    tx.executeWithoutResult(status->{
      var current=lock(h);
      if (current.version()!=h.version() || current.pinVersion()!=h.pinVersion()) return;
      db.sql("""
          insert into ouf_onboarding.csv_vocabulary_refusal
            (practice_id,draft_version,pin_version,revision,request_hash,basis_hash,columns,summary)
          values(:p,:v,:pin,:r,:request,:basis,cast(:columns as integer[]),:summary)
          on conflict(practice_id) do update set draft_version=excluded.draft_version,pin_version=excluded.pin_version,
            revision=excluded.revision,request_hash=excluded.request_hash,basis_hash=excluded.basis_hash,
            columns=excluded.columns,summary=excluded.summary,recorded_at=clock_timestamp()
          """).param("p",h.id()).param("v",h.version()).param("pin",h.pinVersion()).param("r",h.revision()+1)
          .param("request",request).param("basis",basis)
          .param("columns",ordinals.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",","{","}")))
          .param("summary",canonical(refusal.summary)).update();
    });
  }

  private Optional<VocabularyRefusal> vocabularyRefusal(Head h) {
    if (h.pin()==null || h.selection()==null) return Optional.empty();
    return db.sql("""
        select revision,request_hash,basis_hash,columns,summary from ouf_onboarding.csv_vocabulary_refusal
        where practice_id=:p and draft_version=:v and pin_version=:pin
        """).param("p",h.id()).param("v",h.version()).param("pin",h.pinVersion())
        .query((r,i)->new VocabularyRefusal(r.getInt(1),r.getString(2),r.getString(3),
            List.of((Integer[])r.getArray(4).getArray()),document(r.getString(5)))).optional();
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay=2000,
      initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void resume() {
    if (busy.compareAndSet(false,true)) Thread.startVirtualThread(()->{
      try { resumeOne(workloadTenant); }
      catch (RuntimeException unavailable) { LOG.warn("CSV_RECOVERY_UNAVAILABLE"); }
      finally { busy.set(false); }
    });
  }

  // IN_REVIEW keeps its last receipt while references are being checked. The
  // worker owns the same durable wait as VERIFYING, including during an outage.
  private void requestRefresh(Head h) {
    recovery.refresh(h.tenant(),h.id(),h.revision(),h.proofs()!=null,CodelistProfiles.third(h.selection()));
  }

  private Map<String,Object> recheck(Head h,SourceApiRecovery.Assessment work,RowSemantic.Release release,long epoch) {
    var plan=h.meaning();
    var offers=CsvMeaningCatalog.refresh(plan.offers(),plan.references(),release,request->{
      mandate(h,h.batch());
      recovery.beforeDispatch(work.lease());
      return semantic.terms(h.tenant(),request);
    });
    var base=meanings.standing(h.id(),h.revision(),new CsvMeaningHistory.Plan(offers,plan.basis(),plan.origin(),plan.references()));
    var wire=RowCsvMeanings.provisional(base,offers,h.revision()+1);
    var next=wire.deepCopy();
    next.set("source",h.source());
    RowCsvReaderBinding.complete(next,h.proofs());
    RowCsvAccess.useCatalog(next,release.catalog());
    var warnings=JSON.createObjectNode();
    var evidence=hash(RowCsv.freeze(next,storage.getObject().get(h.staging()),h.choices(),warnings).columns());
    var saved=h.selection()==null?null:CodelistCsvV2.proposals(next);
    return tx.execute(status->{
      var current=head(h.tenant(),h.id(),true);
      if (current.revision()!=h.revision() || current.phase().closed()) throw stale();
      // A concurrent draft or an automatic expiry may have advanced the review.
      // Do not quarantine the replacement, or publish from the older snapshot.
      if (current.version()!=h.version()) throw new CatalogChanged(release,epoch);
      mandate(current,current.batch());
      recovery.requireCurrent(work.lease());
      if (catalogEpoch(h.tenant(),true)!=epoch) throw new CatalogChanged(release,epoch);
      if (h.phase()==Phase.IN_REVIEW && db.sql("""
          update ouf_onboarding.approval_challenge set status='INVALIDATED'
            where challenge_id=:c and onboarding_version_id=:p and config_revision=:v
              and status in ('CREATED','EXPIRED')
          """).param("c",h.challenge()).param("p",h.id()).param("v",h.version()).update()!=1) throw stale();
      int version=h.pinVersion()+1;
      savePin(h.id(),h.pin().deepCopy().put("version",version),release);
      saveRevision(h,UUID.randomUUID(),hash(next),next,evidence,warnings,version,h.readerRevision(),hash(wire),saved,
          new CsvMeaningHistory.Plan(offers,wire,plan.origin(),plan.references()));
      recovery.received(h.tenant(),h.id(),h.revision());
      return queueSelection(h,true);
    });
  }

  private void expireChallenge(Head h) {
    if (db.sql("""
        update ouf_onboarding.approval_challenge set status='EXPIRED'
        where challenge_id=:c and onboarding_version_id=:p and config_revision=:v and configuration_hash=:h
          and status in ('CREATED','EXPIRED') and expires_at<=clock_timestamp()
        """).param("c",h.challenge()).param("p",h.id()).param("v",h.version())
        .param("h",configuration(h)).update()!=1) throw stale();
  }

  private boolean renewable(Head h) {
    return h.meaning()!=null && h.phase()==Phase.IN_REVIEW && h.expired() && !termPublication(h)
        && Set.of("CREATED","EXPIRED").contains(h.challengeStatus());
  }

  // IN_REVIEW -> IN_REVIEW. The approval, consent and CSRF are never copied.
  private Head replaceExpired(Head h) {
    if (!renewable(h)) return h;
    return tx.execute(status->{
      db.sql("select lock_version from ouf_onboarding.onboarding_version where onboarding_version_id=:p for update")
          .param("p",h.id()).query(Integer.class).single();
      var current=head(h.tenant(),h.id(),true);
      if (current.version()!=h.version() || !renewable(current)) return current;
      mandate(current,current.batch());
      expireChallenge(current);
      saveReview(current,UUID.randomUUID(),current.terms(),"expiry:"+current.challenge(),configuration(current));
      db.sql("delete from ouf_onboarding.csv_review_reopen where practice_id=:p").param("p",h.id()).update();
      var renewed=head(h.tenant(),h.id(),false);
      var plan=RowCsvTermPlans.latest(db,h.id());
      if(plan.has("binding") && RowCsvTermPlans.reopen(db,plan,termContext(renewed,renewed.challenge())))
        RowCsvTermPlans.persist(db,h.id(),plan,false);
      return renewed;
    });
  }

  private record Expired(UUID practice,UUID challenge) {}

  // Expired reviews and retries share one queue by due time: a review that cannot reopen goes back behind the others.
  private void reopenExpired(String tenant) {
    var expired=db.sql("""
        select p.practice_id,q.challenge_id from ouf_onboarding.csv_practice p
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.state='DRAFT'
          join ouf_onboarding.csv_transition t on t.practice_id=p.practice_id and t.version=v.lock_version
          join ouf_onboarding.csv_revision r on r.practice_id=p.practice_id and r.revision=t.revision
          join ouf_onboarding.approval_challenge q on q.onboarding_version_id=p.practice_id and q.config_revision=t.version
          left join ouf_onboarding.csv_review_reopen w on w.practice_id=p.practice_id and w.challenge_id=q.challenge_id
          where p.tenant_id=:t and p.meaning_enabled and r.meaning_offers is not null and t.phase='IN_REVIEW'
            and q.status in ('CREATED','EXPIRED') and q.expires_at<=clock_timestamp()
            and (w.retry_at is null or w.retry_at<=clock_timestamp())
          order by coalesce(w.retry_at,q.expires_at),p.practice_id limit 16
        """).param("t",tenant).query((r,i)->new Expired(r.getObject(1,UUID.class),r.getObject(2,UUID.class))).list();
    for (var review:expired) {
      try { if (reserveReopening(review)) replaceExpired(head(tenant,review.practice(),false)); }
      catch (RuntimeException blocked) { LOG.warn("CSV_REVIEW_REOPEN_UNAVAILABLE"); }
    }
  }

  // Stored before the attempt: a restart or another instance finds the wait already started.
  private boolean reserveReopening(Expired review) {
    return db.sql("""
        insert into ouf_onboarding.csv_review_reopen as w(practice_id,challenge_id,attempts,retry_at)
          values(:p,:c,1,clock_timestamp()+interval '5 seconds')
        on conflict(practice_id) do update set challenge_id=excluded.challenge_id,
          attempts=case when w.challenge_id=excluded.challenge_id then least(w.attempts+1,5) else 1 end,
          retry_at=clock_timestamp()+make_interval(secs=>case when w.challenge_id=excluded.challenge_id
            then (array[15,60,300,900,900])[w.attempts] else 5 end)
          where w.challenge_id<>excluded.challenge_id or w.retry_at<=clock_timestamp()
        """).param("p",review.practice()).param("c",review.challenge()).update()==1;
  }

  // STALE -> VERIFYING, without a person, only for what the previous version closed after a refusal without a reason.
  // The content is the one already recorded, in a new revision: the mandate, the pin and the lease decide as for any other.
  // One pass over the closed practices, then a pause: a practice that cannot start again never holds back the others.
  private static final Duration REVIVE_PAUSE=Duration.ofMinutes(15);
  private record Sweep(UUID after,Instant next) {}
  private final java.util.concurrent.ConcurrentHashMap<String,Sweep> sweeps=new java.util.concurrent.ConcurrentHashMap<>();

  private void reviveRefused(String tenant) {
    var sweep=sweeps.getOrDefault(tenant,new Sweep(new UUID(0,0),Instant.EPOCH));
    if (Instant.now().isBefore(sweep.next())) return;
    var closed=db.sql("""
        select p.practice_id from ouf_onboarding.csv_practice p
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.state='DRAFT'
          join ouf_onboarding.csv_transition t on t.practice_id=p.practice_id and t.version=v.lock_version
          join ouf_onboarding.csv_revision r on r.practice_id=p.practice_id and r.revision=t.revision
          join ouf_onboarding.csv_reconcile c on c.practice_id=p.practice_id and c.revision=t.revision
          where p.tenant_id=:t and p.practice_id>:after and t.phase='STALE' and t.correction in (:texts)
            and r.meaning_offers is not null
          order by p.practice_id limit 8
        """).param("t",tenant).param("after",sweep.after()).param("texts",List.of(CONFLICT,UNUSABLE)).query(UUID.class).list();
    sweeps.put(tenant,closed.isEmpty()?new Sweep(new UUID(0,0),Instant.now().plus(REVIVE_PAUSE)):new Sweep(closed.getLast(),Instant.EPOCH));
    for (var practice:closed) {
      try { revive(head(tenant,practice,false)); }
      catch (RuntimeException kept) { LOG.warn("CSV_REFUSED_KEPT_CLOSED cause={}",RowRetry.reason(kept)); }
    }
  }

  private void revive(Head h) {
    if (archive.withdrawn(h.tenant(),h.subject(),h.batch())) return;
    var plan=h.meaning();
    var wire=RowCsvMeanings.provisional(plan.basis(),plan.offers(),h.revision()+1);
    var next=wire.deepCopy();
    next.set("source",h.source());
    RowCsvReaderBinding.complete(next,h.proofs());
    RowCsvAccess.useCatalog(next,h.pin().get("catalog"));
    var warnings=JSON.createObjectNode();
    var evidence=hash(RowCsv.freeze(next,storage.getObject().get(h.staging()),h.choices(),warnings).columns());
    tx.executeWithoutResult(status->{
      var current=lock(h);
      mandate(current,current.batch());
      if (current.phase()!=Phase.STALE) throw stale();
      saveRevision(current,UUID.randomUUID(),hash(next),next,evidence,warnings,current.pinVersion(),current.readerRevision(),
          hash(wire),current.selection()==null?null:CodelistCsvV2.proposals(next),plan.revision(wire));
      queueSelection(current,false);
    });
    LOG.warn("CSV_REFUSED_VERIFIED_AGAIN");
  }

  void resumeOne(String tenant) {
    reopenExpired(tenant);
    try { resumeTargets(tenant); }
    catch(RuntimeException unavailable) { LOG.warn("CSV_TARGET_RECOVERY_UNAVAILABLE"); }
    reviveRefused(tenant);
    var work=recovery.nextAssessment(tenant);
    if (work!=null) {
      try { assess(null,work); }
      catch (RuntimeException stopped) { LOG.warn("CSV_ASSESSMENT_STOPPED"); }
    }
  }

  public static Duration retryDelay(RuntimeException failure) {
    var classified=classify(failure);
    var delay=classified.retryDelay();
    // RowBothChecks preserves the other service's Retry-After on the suppressed failure.
    if(classified.database() || delay==null && RowRetry.closes(failure)) return delay;
    for(var suppressed:failure.getSuppressed()) {
      if(suppressed instanceof RuntimeException other) {
        var asked=dependencyDelay(other);
        if(asked!=null && (delay==null || asked.compareTo(delay)>0)) delay=asked;
      }
    }
    return delay;
  }

  /** Null stops retry, zero uses the existing reservation's backoff. */
  public record CsvFailure(Duration retryDelay, boolean database) {}

  public static CsvFailure classify(RuntimeException failure) {
    return switch (DatabaseFailure.classify(failure)) {
      case TEMPORARY -> new CsvFailure(Duration.ZERO,true);
      case PERMANENT -> new CsvFailure(null,true);
      case NONE -> new CsvFailure(dependencyDelay(failure),false);
    };
  }

  static Duration dependencyDelay(RuntimeException failure) {
    if (failure instanceof RowDelivery.Transient pending) return Duration.ofSeconds(pending.retryAfter);
    if (failure instanceof SourceApiFetchPort.Failure f && (f.transientFailure() || f.retryAfter()!=null))
      return Objects.requireNonNullElse(f.retryAfter(),Duration.ZERO);
    if (failure instanceof DomainFailure f && (RowRetry.temporary(f.status().value()) || "SOURCE_ADMISSION_DENIED".equals(f.code()))
        && Boolean.TRUE.equals(f.properties().get("retryable"))) {
      var delay=f.properties().getOrDefault("retryAfter",0);
      if (delay instanceof Number n && n.longValue()>=0) return Duration.ofSeconds(n.longValue());
    }
    return null;
  }

  private static final class CatalogChanged extends RuntimeException {
    final RowSemantic.Release release;
    final long epoch;
    CatalogChanged(RowSemantic.Release release,long epoch) {
      super("ROW_CATALOG_CHANGED");
      this.release=release;
      this.epoch=epoch;
    }
  }

  // The previous version closed the revision with these two texts after any refusal, explained or not.
  // They are no longer written. They only identify what can be verified again, see reviveRefused.
  private static final String CONFLICT="Il servizio di verifica chiede una nuova revisione. Il file e le tue scelte non sono "
      +"stati modificati. L’agente deve proporre di nuovo la stessa tabella.";
  private static final String UNUSABLE="Il servizio di verifica non accetta questa proposta. Il file non è stato modificato. "
      +"L’agente deve correggere la proposta e presentare una nuova revisione.";

  /**
   * A verification stays VERIFYING until its receipt, or becomes STALE with a message, from which a new revision starts:
   * Semantic named what is wrong in the content or found the proof of a column out of date, the mandate was withdrawn,
   * or a legacy proposal lost its catalog.
   * With offers, a new catalog re-enters verification. False means that the verification waits (RowRefusal.Outcome.WAIT)
   * or that the caller classifies the failure.
   */
  private boolean revise(SourceApiRecovery.Assessment work,Head h,RuntimeException error) {
    if (h.revision()!=work.revision() || h.phase()!=Phase.VERIFYING) throw stale();
    var verdict=RowRefusal.of(error,archive.withdrawn(h.tenant(),h.subject(),h.batch()));
    if (verdict.outcome()==RowRefusal.Outcome.CLOSED) return revise(work.lease(),h,null,RowCsvCorrection.WITHDRAWN.message);
    if (error instanceof CatalogChanged changed) return revise(work.lease(),h,changed,RowCsvCorrection.CATALOG.message);
    if (h.meaning()!=null && error instanceof DomainFailure failure && "ROW_STALE_VERSION".equals(failure.code())) {
      long epoch=catalogEpoch(h.tenant(),false);
      var release=catalog(h);
      if (!release.matches(h.pin())) throw new CatalogChanged(release,epoch);
    }
    // Earlier content has proofs that are just as old, and the choice of the person is not the reason.
    boolean reverify=verdict.outcome()==RowRefusal.Outcome.REVERIFY;
    if (error instanceof SourceApiFetchPort.Failure f && "SOURCE_REQUEST_REJECTED".equals(f.code())) {
      long epoch=catalogEpoch(h.tenant(),false);
      var release=catalog(h);
      if (!release.matches(h.pin())) return revise(work.lease(),h,new CatalogChanged(release,epoch),RowCsvCorrection.CATALOG.message);
      return !reverify && giveBack(work,h,CONFLICT,new CsvMeaningHistory.Refusal("REFUSED",Set.of())) || correct(work,h,verdict);
    }
    var refusal=h.meaning()==null?null:refusal(error);
    if (refusal!=null) {
      long epoch=catalogEpoch(h.tenant(),false);
      var release=catalog(h);
      if (!release.matches(h.pin())) throw new CatalogChanged(release,epoch);
      return !reverify && giveBack(work,h,UNUSABLE,refusal) || correct(work,h,verdict);
    }
    return correct(work,h,verdict);
  }

  /** Back to the proposal only when a code says what to change or to check again. The code stays with the revision it closed. */
  private boolean correct(SourceApiRecovery.Assessment work,Head h,RowRefusal.Verdict verdict) {
    if (verdict.outcome()!=RowRefusal.Outcome.CORRECT && verdict.outcome()!=RowRefusal.Outcome.REVERIFY) return false;
    return revise(work.lease(),h,null,canonical(JSON.createObjectNode().put("refusal",verdict.code())
        .put("message",RowRefusal.message(verdict.code()))));
  }

  /** Null when the error says nothing definitive about the chosen content: then the verification waits. */
  private static CsvMeaningHistory.Refusal refusal(RuntimeException error) {
    if (error instanceof CodelistPractice.Abstention abstention)
      return new CsvMeaningHistory.Refusal("ABSTAINED",abstention.fields());
    boolean refused=error instanceof DomainFailure f && "CODELIST_EXCHANGE_REJECTED".equals(f.code())
        || error instanceof IllegalArgumentException
            && ("ROW_SIZE".equals(error.getMessage()) || RowCsvReaderProofs.ERRORS.contains(String.valueOf(error.getMessage())));
    for (Throwable cause=error;!refused && cause instanceof RuntimeException step;cause=cause.getCause())
      refused=RowRetry.definitive(step);
    return refused?new CsvMeaningHistory.Refusal("REFUSED",Set.of()):null;
  }

  /** The person's selection is refused. The verified content before it becomes the next revision. */
  private record GivenBack(CsvMeaningHistory.Return previous,ObjectNode basis,String evidence,ObjectNode warnings) {}

  private GivenBack previous(Head h,CsvMeaningHistory.Refusal refusal) {
    var plan=h.meaning();
    var previous=plan==null || h.revision()==plan.origin()?null:meanings.previous(h.id(),h.revision(),plan,refusal).orElse(null);
    if (previous==null) return null;
    var next=previous.basis().deepCopy();
    next.set("source",h.source());
    RowCsvReaderBinding.complete(next,h.proofs());
    RowCsvAccess.useCatalog(next,h.pin().get("catalog"));
    var warnings=JSON.createObjectNode();
    return new GivenBack(previous,next,hash(RowCsv.freeze(next,storage.getObject().get(h.staging()),h.choices(),warnings).columns()),warnings);
  }

  // The refused revision has just been closed, as BLOCKED or STALE. The record of the refusal, the next revision
  // and its verification commit with that transition: after a crash either all or none of them exist.
  private void giveBack(Head closed,GivenBack back) {
    var plan=closed.meaning();
    var wire=back.previous().basis();
    meanings.refuse(closed.id(),closed.revision(),back.previous());
    saveRevision(closed,UUID.randomUUID(),hash(back.basis()),back.basis(),back.evidence(),back.warnings(),closed.pinVersion(),
        closed.readerRevision(),hash(wire),closed.selection()==null?null:CodelistCsvV2.proposals(back.basis()),plan.revision(wire));
    recovery.received(closed.tenant(),closed.id(),closed.revision());
    queueSelection(closed,false);
  }

  private boolean giveBack(SourceApiRecovery.Assessment work,Head h,String message,CsvMeaningHistory.Refusal refusal) {
    var back=previous(h,refusal);
    if (back==null) return false;
    tx.executeWithoutResult(status->{
      var current=lock(h);
      mandate(current,current.batch());
      recovery.requireCurrent(work.lease());
      advance(current.id(),current,Phase.STALE,message,false);
      giveBack(head(h.tenant(),h.id(),true),back);
    });
    LOG.warn("CSV_MEANING_REFUSED reason={}",refusal.reason());
    return true;
  }

  private boolean revise(SourceApiRecovery.Lease lease,Head h,CatalogChanged changed,String message) {
    if (h.meaning()!=null && changed!=null) throw changed;
    tx.executeWithoutResult(status->{
      var current=lock(h);
      if (current.meaning()!=null) recovery.requireCurrent(lease);
      if (changed!=null) {
        if (catalogEpoch(current.tenant(),true)!=changed.epoch) throw stale();
        savePin(current.id(),current.pin().deepCopy().put("version",current.pinVersion()+1),changed.release);
      }
      advance(current.id(),current,Phase.STALE,message,changed!=null);
    });
    return true;
  }

  static String readerCause(RuntimeException error,boolean catalog) {
    if (error instanceof SourceApiFetchPort.Failure f)
      return catalog && "SOURCE_UNAVAILABLE".equals(f.code())?"CATALOG_UNAVAILABLE":f.code();
    if (error instanceof DomainFailure f && f.status().value()==429) return "SOURCE_RATE_LIMITED";
    return "SOURCE_OUTCOME_UNKNOWN";
  }

  /** What the agent has to do when a proposal is refused with this code. */
  public static String refused(String code) { return RowRefusal.instruction(code); }

  private Map<String,Object> stopped(SourceApiRecovery.Assessment work,RuntimeException error,boolean catalog) {
    if (!recovery.open(work)) { // Answered, replaced or closed in the meantime.
      recovery.settle(work,false);
      var h=head(work.tenant(),work.practice(),false);
      if (h.revision()==work.revision() && h.refusal()!=null) return recorded(h);
      if (h.revision()==work.revision()?h.receipt()!=null:h.meaning()!=null) return result(h);
      throw error;
    }
    var current=head(work.tenant(),work.practice(),false);
    boolean meaning=current.meaning()!=null && current.revision()==work.revision();
    if (meaning && (current.phase()==Phase.IN_REVIEW || current.phase()==Phase.PASS))
      return waitForDependency(work,error,catalog);
    boolean ended=false;
    try { ended=revise(work,current,error); }
    catch (CatalogChanged newer) { return waitForDependency(work,newer,true); }
    catch (RuntimeException later) {
      if (meaning) return waitForDependency(work,later,catalog);
      LOG.warn("CSV_REVISION_DELAYED cause={}",later.getClass().getSimpleName());
    }
    if (ended) {
      var next=head(work.tenant(),work.practice(),false);
      if (next.revision()>work.revision()) return result(next);
      LOG.warn("CSV_ASSESSMENT_ENDED cause={}",next.refusal()==null?RowRetry.reason(error):next.refusal());
      recovery.settle(work,true);
      // The command was recorded. What to correct is read from the practice, not from the outcome of the command.
      if (next.refusal()!=null) return recorded(next);
      throw stale();
    }
    if (current.phase()==Phase.VERIFYING && RowRetry.refused(error)) {
      // A refusal without a usable reason may be a defect of a service: the same content is asked again, ever more rarely.
      LOG.warn("CSV_ASSESSMENT_WAITING cause=UNEXPLAINED_REFUSAL");
      recovery.settle(work,Duration.ZERO,"SOURCE_UNAVAILABLE",false);
      return result(head(work.tenant(),work.practice(),false));
    }
    if (work.lease().reader() || meaning) return waitForDependency(work,error,catalog);
    var asked=Objects.requireNonNullElse(retryDelay(error),Duration.ZERO);
    String cause=error instanceof SourceApiFetchPort.Failure f && f.transientFailure()?f.code():
        "ACCESS".equals(RowRetry.reason(error))?"SOURCE_ADMISSION_DENIED":"SOURCE_UNAVAILABLE";
    recovery.settle(work,asked,cause,false);
    return result(head(work.tenant(),work.practice(),false));
  }

  private Map<String,Object> waitForDependency(SourceApiRecovery.Assessment work,RuntimeException error,boolean catalog) {
    // D-155: nobody is asked to restart these verifications, whatever the dependency answered.
    // Repeated without a person, so the log is the only place that can say why it does not end.
    LOG.warn("CSV_VERIFICATION_WAITS cause={}",RowRetry.trace(error));
    var delay=error instanceof CatalogChanged?Duration.ZERO:Objects.requireNonNullElse(retryDelay(error),Duration.ZERO);
    recovery.settle(work,delay,"ACCESS".equals(RowRetry.reason(error))?"SOURCE_ADMISSION_DENIED":readerCause(error,catalog),false);
    return result(head(work.tenant(),work.practice(),false));
  }

  // No network call holds the practice lock. The durable verification is reused after
  // a crash between resolving the selected terms and requesting the model assessment.
  private Head prepareMeaning(Head h,SourceApiRecovery.Assessment work,RowSemantic.Release release,long epoch) {
    var basis=h.basis().deepCopy();
    var reading=reading(h);
    require(reading.digest().equals(h.digest()),"VALUE_EVIDENCE_MISSING");
    var frozen=reading.frozen();
    var columns=frozen.columns();
    Runnable authority=()->tx.executeWithoutResult(status->{
      var current=lock(h);
      mandate(current,current.batch());
      recovery.beforeDispatch(work.lease());
    });
    var selection=new RowCsvTerms(basis,h.pin(),localKeyEnabled());
    authority.run();
    var reply=semantic.terms(h.tenant(),selection.request());
    RowRetry.same(reply==null || !RowSemantic.TERM_NOT_IN_RELEASE.equals(reply.path("code").textValue()),RowSemantic.TERM_NOT_IN_RELEASE);
    var terms=selection.configuration(reply);
    boolean vocabulary=!CodelistCsvV2.proposals(basis).isEmpty();
    var receipts=vocabulary?CodelistPractice.verifyCsv(basis,h.pin(),
        RowCsvRows.entering(basis.get("plan"),columns,frozen.asset().get("rowGroups")),semantic,authority,h.readers()):JSON.createArrayNode();
    var prior=JSON.createObjectNode().put("revision",h.revision()-1);
    // These checks read only the stored selection. Their outcome cannot change by waiting.
    try {
      RowDraft.human(h.analysis(),h.pin(),h.source(),basis,prior,localKeyEnabled());
      if (h.proofs()!=null) RowDraft.readers(basis,h.proofs());
    } catch (IllegalArgumentException invalid) { throw new RowRetry.Definitive(invalid.getMessage()); }
    RowCodelist.verifyDraft(basis,h.pin(),release,columns,semantic,authority);
    require(selection.request().equals(new RowCsvTerms(basis,h.pin(),localKeyEnabled()).request()),"ROW_TERMS_RELEASE");
    return tx.execute(status->{
      var current=lock(h);
      mandate(current,current.batch());
      recovery.beforeDispatch(work.lease());
      if (!current.pendingMeaning()) throw stale();
      if (catalogEpoch(h.tenant(),true)!=epoch) throw new CatalogChanged(release,epoch);
      db.sql("""
          insert into ouf_onboarding.csv_meaning_verification(practice_id,revision,basis,term_configuration)
          values(:p,:r,:basis,:terms)
          """).param("p",h.id()).param("r",h.revision()).param("basis",canonical(basis)).param("terms",canonical(terms)).update();
      if (vocabulary) CodelistReview.saveCsv(db,basis,receipts,h.version(),h.pin());
      return head(h.tenant(),h.id(),false);
    });
  }

  // The committed command already authorizes this exact assessment. On recovery use only
  // its still-active table mandate. No HUMAN credential or caller session is replayed.
  private Map<String,Object> assess(Supplier<PrincipalContext> caller,SourceApiRecovery.Assessment work) {
    ObjectNode reply=null;
    RuntimeException failure=null;
    Head recorded;
    int requestVersion;
    boolean catalog=true;
    try {
      var pending=head(work.tenant(),work.practice(),false);
      requestVersion=pending.version();
      if (pending.revision()!=work.revision() || pending.phase()==Phase.STALE) throw stale();
      boolean refresh=pending.meaning()!=null && (pending.phase()==Phase.IN_REVIEW || pending.phase()==Phase.PASS);
      if (!refresh && (pending.receipt()!=null || pending.phase()!=Phase.VERIFYING)) {
        recovery.settle(work,false);
        return result(pending);
      }
      if (System.nanoTime()-work.lease().dispatchUntil()>=0) {
        if (work.lease().reader()) throw new SourceApiRecovery.MissedDispatch();
        throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
      }
      mandate(pending,pending.batch());
      long epoch=catalogEpoch(pending.tenant(),false);
      var release=pending.selection()!=null?CodelistProfiles.catalog(semantic,pending.selection(),pending.tenant(),pending.proofs()!=null,true)
          :pending.proofs()==null?semantic.catalog(pending.tenant()):semantic.readerCatalog(pending.tenant(),true);
      catalog=false;
      if (!release.matches(pending.pin())) {
        if (pending.meaning()!=null) return recheck(pending,work,release,epoch);
        throw new CatalogChanged(release,epoch);
      }
      if (refresh) {
        recovery.settle(work,false);
        return result(pending);
      }
      var h=pending.pendingMeaning()?prepareMeaning(pending,work,release,epoch):pending;
      var request=JSON.createObjectNode().put("practiceRef",h.id().toString()).put("analysisId",h.analysis().toString())
          .put("expectedVersion",h.version());
      if (h.proofs()!=null) {
        request.put("batchId",h.batch()).put("expectedRevision",h.readerRevision());
        RowCsvReaderBinding.check(request,h.id(),h.batch(),h.analysis(),h.readerRevision());
      }
      request.set("basis",h.basis());
      CodelistProfiles.attach(request,h.basis());
      try {
        reply=semantic.assessCsv(h.tenant(),request,()->tx.executeWithoutResult(status->{
          var current=lock(h);
          if (caller!=null) proposalAuthority(caller.get(),current,current.batch());
          else mandate(current,current.batch());
          recovery.beforeDispatch(work.lease());
        }));
      } catch (RuntimeException error) { failure=error; }
      // A timeout may follow a committed callback. Always reconcile before scheduling another send.
      recorded=head(h.tenant(),h.id(),false);
      if (recorded.revision()!=work.revision() || recorded.receipt()==null) {
        if (failure!=null) throw failure;
        throw stale();
      }
    } catch (SourceApiRecovery.MissedDispatch expired) {
      recovery.missedDispatch(work.lease());
      return result(head(work.tenant(),work.practice(),false));
    } catch (RuntimeException error) {
      return stopped(work,error,catalog);
    }
    if (reply!=null) require(reply.size()==3 && reply.path("version").isInt()
        && reply.get("version").intValue()==(recorded.warnings()==null?recorded.version():requestVersion+1)
        && recorded.model().at("/result/status").equals(reply.get("state"))
        && recorded.receipt().toString().equals(reply.path("receiptRef").textValue()),"ROW_RECEIPT");
    return result(recorded);
  }

  /** The receipt of a command whose verification has already ended: its own version, never a later one. */
  private Map<String,Object> recorded(Head h) {
    int version=db.sql("select expected_version from ouf_onboarding.csv_revision where practice_id=:p and revision=:r")
        .param("p",h.id()).param("r",h.meaning()==null?h.revision():h.meaning().origin()).query(Integer.class).single();
    var out=continuation(h).result(Phase.VERIFYING.name());
    out.put("version",version);
    return out;
  }

  private Map<String,Object> result(Head h) {
    return continuation(h).result(h.receipt()==null?h.phase().name():h.model().at("/result/status").asText());
  }

  private void checkService(Head h,PrincipalContext actor,Scope scope,String capability) {
    if (!h.tenant().equals(actor.tenantId())) throw new SecurityException();
    grants.requireCsv(actor,h.sourceId(),capability);
    if (!scope.analysisId().equals(h.analysis())) throw stale();
    mandate(h,h.batch());
  }

  public ObjectNode evidence(Supplier<PrincipalContext> caller,Scope scope,int version,JsonNode body,int offset,int limit) {
    var actor=caller.get();
    var h=serviceHead(actor,scope.practiceRef(),RowFileReview.EVIDENCE,null);
    if (!scope.analysisId().equals(h.analysis())) throw stale();
    if (h.pendingMeaning()) throw stale();
    RowModelService.checkCallbackNegotiation(body,h.basis(),codes(h),scope,h.readers());
    String profileHash=body.path("profileHash").textValue();
    mandate(h,h.batch());
    if (h.phase()!=Phase.VERIFYING || version!=h.version() || !hash(h.source()).equals(profileHash)) throw stale();
    live(h);
    var reading=reading(h);
    require(reading.digest().equals(h.digest()),"VALUE_EVIDENCE_MISSING");
    var page=RowCsv.page(h.basis(),reading,profileHash,offset,Math.min(limit,pageRows),pageBytes);
    live(h);
    return tx.execute(status->{
      checkService(lock(h),caller.get(),scope,RowFileReview.EVIDENCE);
      int end=page.get("nextOffset").isNull()?h.source().at("/observed/rowCount").intValue():page.get("nextOffset").intValue();
      if (offset>0 && !db.sql("""
          select exists(select from ouf_onboarding.csv_page where practice_id=:p and revision=:r and end_offset=:o)
          """).param("p",h.id()).param("r",h.revision()).param("o",offset).query(Boolean.class).single()) throw stale();
      db.sql("""
          insert into ouf_onboarding.csv_page(practice_id,revision,end_offset) values(:p,:r,:o) on conflict do nothing
          """).param("p",h.id()).param("r",h.revision()).param("o",end).update();
      return page;
    });
  }

  private Optional<Event> receipt(PrincipalContext actor,UUID practice,int version,String digest) {
    return db.sql("""
        select c.receipt_id,c.recorded_at,cast(c.model as jsonb)#>>'{result,status}' outcome
          from ouf_onboarding.csv_revision r join ouf_onboarding.csv_receipt c using(practice_id,revision)
          where r.practice_id=:p and r.expected_version=:v and c.callback_hash=:h
        """).param("p",practice).param("v",version).param("h",digest)
        .query((r,i)->new Event(version+1,r.getObject(1,UUID.class),r.getTimestamp(2).toInstant(),digest,
            JSON.createObjectNode().put("state",r.getString(3)),actor.subjectId(),actor.authenticationContextRef())).optional();
  }

  public Event attest(Supplier<PrincipalContext> caller,Scope scope,int version,JsonNode body) {
    var actor=caller.get();
    var h=serviceHead(actor,scope.practiceRef(),RowModelService.ATTEST,null);
    if (h.pendingMeaning()) throw stale();
    if (!scope.analysisId().equals(h.analysis())) throw stale();
    mandate(h,h.batch());
    if (!h.sourceId().equals(body.at("/model/source/sourceId").textValue())) throw new SecurityException();
    String digest=hash(body);
    if (h.phase()!=Phase.VERIFYING || h.version()!=version)
      return tx.execute(status->{
        // A later revision may negotiate differently. The digest identifies the callback already accepted.
        checkService(head(h.tenant(),h.id(),true),caller.get(),scope,RowModelService.ATTEST);
        return receipt(actor,h.id(),version,digest).orElseThrow(RowModelArchive::stale);
      });
    RowModelService.checkCallbackNegotiation(body,h.basis(),codes(h),scope,h.readers());
    if (h.proofs()!=null)
      require(h.analysis().toString().equals(body.at("/model/analysisId").textValue()),RowCsvReaderProofs.BINDING);
    var model=body.required("model");
    require(model.isObject() && !model.path("result").has("approval") && RowDraft.basis(model).equals(h.basis())
        && h.pin().get("generation").equals(body.get("generation")),
        h.proofs()==null?"ROW_PENDING_BASIS":RowCsvReaderProofs.BINDING);
    if (h.proofs()!=null) RowDraft.readers(model,h.proofs());
    RowModel.validate(model,body.required("manifest"),localKeyEnabled());
    String outcome=model.at("/result/status").asText();
    require(Set.of("PASS","BLOCKED").contains(outcome),"ROW_STATUS");
    boolean pass="PASS".equals(outcome);
    RowCsvCapacity.Size size=null;
    RowCsvChecked checked=null;
    com.fasterxml.jackson.databind.JsonNode rowOutcome=null;
    ObjectNode numbers=null;
    var tuples=JSON.createObjectNode();
    RowCsvRows judged=null;
    final ObjectNode counts;
    if (pass) {
      boolean semanticPass=false;
      for (var rule:model.at("/result/rules"))
        semanticPass|="SEMANTIC".equals(rule.path("owner").asText()) && "PASS".equals(rule.path("status").asText());
      require(semanticPass,"SEMANTIC_REQUIRED");
      // The model is the saved basis plus its result, so the reading of the pages is the reading of the model.
      var reading=reading(h);
      require(reading.digest().equals(h.digest()),"VALUE_EVIDENCE_MISSING");
      var frozen=reading.frozen();
      requireKeys(h,model);
      RowCsv.keys(model,frozen,localKeyEnabled());
      if (RowCsvNumbers.numbered(model)) numbers=RowCsvNumbers.facts(model,frozen.asset());
      rowOutcome=frozen.asset().get("rowGroups");
      counts=frozen.counts(model.get("plan"),h.opening()!=null);
      if (h.selection()!=null && CodelistPractice.present(model)) {
        var proposals=savedProposals(h);
        for (var leaf:model.at("/plan/leaves")) if (CodelistPractice.verified(leaf)) {
          String field=leaf.required("field").asText();
          tuples.set(field,RowCsvRows.nullTuple(proposals.required(field).required("proposal"),
              frozen.columns(),model.get("plan"),rowOutcome));
        }
      }
      // The question needs every column of the file, also those that the reading does not keep.
      if (h.meaning()!=null && RowCsvRows.repeated(rowOutcome))
        judged=RowCsv.freeze(model,storage.getObject().get(h.staging()),h.choices()).rows();
      checked=reading.checked(frozen);
      size=RowCsvCapacity.measure(model,frozen);
    } else counts=null;
    var file=checked;
    var measured=size;
    if (counts!=null) counts.put("questionCount",judged==null?0:judged.identical().size())
        .set("questions",RowCsvRowOutcome.json(judged==null?List.of():judged.questions(RowCsvRowOutcome.QUESTIONS)));
    if (numbers!=null) counts.set("rowNumbers",numbers);
    if (!tuples.isEmpty()) counts.set("nullTuples",tuples);
    var rows=rowOutcome;
    long epoch=h.meaning()==null?0:catalogEpoch(h.tenant(),false);
    live(h);
    var back=pass?null:previous(h,new CsvMeaningHistory.Refusal("BLOCKED",failed(model)));
    var event=tx.execute(status->{
      var now=head(h.tenant(),h.id(),true);
      checkService(now,caller.get(),scope,RowModelService.ATTEST);
      if (h.meaning()!=null && now.version()==version && catalogEpoch(h.tenant(),true)!=epoch) throw stale();
      if (now.phase()==Phase.VERIFYING && now.version()==version) {
        RowModelService.checkCallbackNegotiation(body,now.basis(),codes(now),scope,now.readers());
        if (pass && !db.sql("""
            select exists(select from ouf_onboarding.csv_page where practice_id=:p and revision=:r and end_offset=:o)
            """).param("p",h.id()).param("r",h.revision()).param("o",h.source().at("/observed/rowCount").intValue())
            .query(Boolean.class).single()) throw stale();
        db.sql("""
            insert into ouf_onboarding.csv_receipt(practice_id,revision,receipt_id,callback_hash,model,manifest)
            values(:p,:r,:id,:h,:model,:manifest)
            """).param("p",h.id()).param("r",h.revision()).param("id",UUID.randomUUID()).param("h",digest)
            .param("model",canonical(model)).param("manifest",canonical(body.get("manifest"))).update();
        if (measured!=null) saveSize(h,measured);
        if (rows!=null) saveOutcome(h,rows,counts);
        advance(now,pass?Phase.PASS:Phase.BLOCKED);
        // With a list to choose, the new card waits for the differences: see followComparison.
        if (pass && now.warnings()!=null && now.opening()==null) prepareReplacementReview(now);
        if (back!=null) giveBack(head(now.tenant(),now.id(),true),back);
        else recovery.received(now.tenant(),now.id(),now.revision());
      }
      return receipt(actor,h.id(),version,digest).orElseThrow(RowModelArchive::stale);
    });
    if (file!=null) readings.keep(new RowCsvChecked.Key(h.id(),h.staging(),hash(model),
        h.pin().at("/typedColumns/proofHash").textValue(),h.proofs()==null?null:h.proofs().rule(),localKeyEnabled(),h.choices()),file);
    return event;
  }

  // With the receipt: the rows that wait are part of what the person approves.
  private void saveOutcome(Head h,com.fasterxml.jackson.databind.JsonNode rows,ObjectNode counts) {
    db.sql("""
        insert into ouf_onboarding.csv_row_outcome(practice_id,revision,outcome_hash,row_count,entered_rows,held_rows,counts)
        values(:p,:r,:h,:rows,:entered,:held,:counts)
        """).param("p",h.id()).param("r",h.revision()).param("h",hash(rows)).param("rows",counts.get("rows").intValue())
        .param("entered",counts.get("entered").intValue()).param("held",counts.get("held").intValue())
        .param("counts",canonical(counts)).update();
  }

  private record RowTotals(int rows,int entered,int held,ObjectNode counts) {
    ObjectNode page() { return counts.deepCopy().without(List.of("questions","questionCount","nullTuples")); }
    RowCsvRowOutcome.Decision decision(Head h) {
      return RowCsvRowOutcome.reviewed(h.model(),told(h.phase()==Phase.PASS || h.phase()==Phase.IN_REVIEW),counts);
    }
    /** @param open whether the person can still answer: after the approval there is no question. */
    ObjectNode told(boolean open) {
      return RowCsvRowOutcome.of(counts,open?counts.get("questions"):JSON.createArrayNode(),open?counts.get("questionCount").intValue():0);
    }
  }

  /** The rows of the verified revision. Empty until the model passes. */
  private Optional<RowTotals> rowTotals(Head h) {
    if (h.model()==null) return Optional.empty();
    return db.sql("select row_count,entered_rows,held_rows,counts from ouf_onboarding.csv_row_outcome where practice_id=:p and revision=:r")
        .param("p",h.id()).param("r",h.model().required("revision").intValue())
        .query((r,i)->new RowTotals(r.getInt(1),r.getInt(2),r.getInt(3),document(r.getString(4)))).optional();
  }

  /** What Semantic has counted, without the rows that stay out: it received them without values. */
  private com.fasterxml.jackson.databind.node.ArrayNode codelists(Head h) {
    var all=CodelistReview.summaries(db,h.id(),h.model());
    if (!all.isEmpty()) rowTotals(h).ifPresent(totals->{
      for (var one:all) {
        var tuple=totals.counts().path("nullTuples").get(one.path("field").asText());
        RowCsvRows.onlyEntering((ObjectNode)one,totals.rows()-totals.entered(),tuple);
      }
    });
    return all;
  }

  private void saveSize(Head h,RowCsvCapacity.Size size) {
    db.sql("""
        insert into ouf_onboarding.csv_lot_size(practice_id,revision,file_rows,included_rows,
          elements,state_bytes,delivery_bytes,own_elements,own_state_bytes,own_delivery_bytes)
        values(:p,:r,:rows,:included,:e,:s,:d,:oe,:os,:od) on conflict do nothing
        """).param("p",h.id()).param("r",h.revision()).param("rows",size.fileRows()).param("included",size.includedRows())
        .param("e",size.load().elements()).param("s",size.load().stateBytes()).param("d",size.load().deliveryBytes())
        .param("oe",size.own().elements()).param("os",size.own().stateBytes()).param("od",size.own().deliveryBytes()).update();
  }

  /** The size is a fact of the receipt. Whether it fits is decided at every reading, with the limits of today. */
  private Optional<RowCsvCapacity.Excess> excess(Head h) {
    return db.sql("select * from ouf_onboarding.csv_lot_size where practice_id=:p and revision=:r")
        .param("p",h.id()).param("r",h.revision())
        .query((r,i)->new RowCsvCapacity.Size(r.getInt("file_rows"),r.getInt("included_rows"),
            new RowCsvCapacity.Load(r.getLong("elements"),r.getLong("state_bytes"),r.getLong("delivery_bytes")),
            new RowCsvCapacity.Load(r.getLong("own_elements"),r.getLong("own_state_bytes"),r.getLong("own_delivery_bytes"))))
        .optional().flatMap(size->RowCsvCapacity.check(h.model(),size,lotLimits()));
  }

  // A receipt of an earlier version has no size yet. Outside any transaction, because it reads the file.
  private void ensureSize(Head h) {
    if (h.receipt()==null || db.sql("select exists(select from ouf_onboarding.csv_lot_size where practice_id=:p and revision=:r)")
        .param("p",h.id()).param("r",h.revision()).query(Boolean.class).single()) return;
    saveSize(h,RowCsvCapacity.measure(h.model(),RowCsv.freeze(h.model(),storage.getObject().get(h.staging()),h.choices())));
  }

  private static Set<String> failed(JsonNode model) {
    var fields=new HashSet<String>();
    for (var rule:model.at("/result/rules"))
      if (!Set.of("PASS","DEFERRED").contains(rule.path("status").asText())) fields.addAll(RowModel.strings(rule.path("fields")));
    return fields;
  }

  // Resolve only the authenticated tenant's indexed R1 scope. Never dispatch or record a page.
  public long readerEpoch(Supplier<PrincipalContext> caller,String scope,String capability) {
    if (!typedEnabled()) return 0;
    var actor=caller.get();
    if (verifier.isBlank() || !verifier.equals(actor.servicePrincipalId())
        || !actor.tenantId().equals(workloadTenant)) throw new SecurityException();
    record Target(UUID practice,UUID profile,int version) {}
    var target=db.sql("""
        select r.practice_id,p.profile_id,r.expected_version from ouf_onboarding.csv_revision r
        join ouf_onboarding.csv_practice p using(practice_id)
        where r.reader_scope=:scope and r.tenant_id=:tenant and p.tenant_id=:tenant
        """).param("scope",scope).param("tenant",actor.tenantId())
        .query((r,i)->new Target(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getInt(3)))
        .optional().orElseThrow(SecurityException::new);
    var h=serviceHead(actor,PIN.equals(capability)?target.profile():target.practice(),capability,null);
    if (h.pendingMeaning() || h.proofs()==null || h.readerRevision()==null || h.phase()!=Phase.VERIFYING
        || h.version()!=target.version() || !scope.equals(RowCsvReaderBinding.scope(h.tenant(),h.id(),h.version()))) return 0;
    mandate(h,h.batch());
    if (!PIN.equals(capability)) {
      var reading=reading(h);
      if (!reading.digest().equals(h.digest())) return 0;
      if (EVIDENCE.equals(capability)) RowCsv.page(h.basis(),reading,hash(h.source()),0,pageRows,pageBytes);
      else RowDraft.readers(h.basis(),h.proofs());
    }
    long remote=semantic.readerReady(scope,false,"CATALOG_UNAVAILABLE");
    if (remote<=0) return 0;
    return tx.execute(status->{
      var current=lock(h);
      if (!actor.equals(caller.get())) throw new SecurityException();
      checkService(current,actor,new Scope(h.id(),h.analysis()),capability);
      var pin=projectPin(current,false,false,settled(current));
      var progress=db.sql("""
          select count(*) from ouf_onboarding.csv_page where practice_id=:p and revision=:r
          """).param("p",h.id()).param("r",h.revision()).query(Long.class).single();
      if (RowModelService.ATTEST.equals(capability) && !db.sql("""
          select not pg_is_in_recovery() and current_setting('transaction_read_only')='off'
            and has_table_privilege('ouf_onboarding.csv_receipt','INSERT')
            and not exists(select from ouf_onboarding.csv_receipt where practice_id=:p and revision=:r)
          """).param("p",h.id()).param("r",h.revision()).query(Boolean.class).single()) return 0L;
      var state=JSON.createArrayNode().add(scope).add(capability).add(hash(pin)).add(h.readerRevision())
          .add(progress).add(catalogEpoch(h.tenant(),true)).add(Long.toString(remote));
      return 1+Long.parseLong(hash(state).substring(7,22),16);
    });
  }

  void invalidate(PrincipalContext actor,RowSemantic.Release release) {
    invalidate(actor,release,null,null);
  }

  @Value("${ouf.onboarding.row-model.references-enabled:false}") private boolean referencesEnabled;

  private boolean referencePending(Head h) {
    if(h.withdrawn() || h.challenge()==null || h.model()==null) return false;
    boolean published=h.phase()==Phase.APPROVED && "CONFIRMED".equals(h.challengeStatus());
    if(!published && (h.phase()!=Phase.IN_REVIEW || h.expired() || !"CREATED".equals(h.challengeStatus()))) return false;
    String active=published?"select 1 "+CsvVersionDestinations.LISTED+" and p.practice_id=:p":"""
        select 1 where not exists(select from ouf_authorization.row_iam_revocation
          where tenant_id=:t and source_id=:s and closes)
        """;
    var query=db.sql("""
        select exists(select from ouf_onboarding.csv_reference_work
          where practice_id=:p and operation='DISCOVER' and tenant_id=:t and source_id=:s
            and state='DONE' and review_version=:v and review_revision=:r
            and review_until>clock_timestamp() and cardinality(pending_rules)>0
            and exists(
        """+active+"))").param("p",h.id()).param("t",h.tenant()).param("s",h.sourceId())
        .param("v",h.version()).param("r",h.revision());
    if(published) query.param("i",h.issuer()).param("u",h.subject());
    return query.query(Boolean.class).single();
  }

  private long advanceCatalog(String tenant) {
    if(referencesEnabled) db.sql("insert into ouf_onboarding.csv_reference_wake(tenant_id) values(?)").param(tenant).update();
    return db.sql("""
        insert into ouf_onboarding.csv_catalog_epoch as e(tenant_id,epoch) values(:t,1)
        on conflict(tenant_id) do update set epoch=e.epoch+1 returning epoch
        """).param("t",tenant).query(Long.class).single();
  }

  void invalidate(PrincipalContext actor,RowSemantic.Release release,String event,String digest) {
    if (!actor.scopes().equals(Set.of(RowModelService.INVALIDATE))) throw new SecurityException();
    // Commit the barrier before scanning. A concurrent first pin is either visible to the scan
    // or sees this change under the shared lock and must re-read the release.
    String tenant=actor.tenantId();
    Long barrier=tx.execute(status->{
      if(event==null) return advanceCatalog(tenant);
      var row=db.sql("""
          select csv_epoch,completed from ouf_onboarding.row_model_catalog_event
          where tenant_id=:t and event_id=:id and request_hash=:hash for update
          """).param("t",tenant).param("id",event).param("hash",digest).query().singleRow();
      if(Boolean.TRUE.equals(row.get("completed"))) return null;
      if(row.get("csv_epoch")!=null) return (Long)row.get("csv_epoch");
      long next=advanceCatalog(tenant);
      db.sql("update ouf_onboarding.row_model_catalog_event set csv_epoch=:epoch where tenant_id=:t and event_id=:id")
          .param("epoch",next).param("t",tenant).param("id",event).update();
      return next;
    });
    if(barrier==null) return;
    long epoch=catalogEpoch(tenant,false);
    if(epoch!=barrier && !release.equals(semantic.catalog(tenant))) throw stale();
    UUID cursor=null;
    RuntimeException delayed=null;
    do {
      var page=db.sql("""
          select practice_id from ouf_onboarding.csv_practice p join ouf_onboarding.onboarding_version v
            on v.onboarding_version_id=p.practice_id join ouf_onboarding.source s on s.source_id=p.source_id
          where p.tenant_id=:t and v.state='DRAFT' and s.status<>'DISABLED'
            and ((case when p.codelist_selection::jsonb#>>'{extensions,0}'='ouf.codelist.v3' then :third else :joint end) or p.codelist_selection is null or exists(select from ouf_onboarding.csv_codelist_revocation where practice_id=p.practice_id))
            and (:typed or not exists(select from ouf_onboarding.csv_reader_proofs rp where rp.practice_id=p.practice_id))
            and (cast(:cursor as uuid) is null or practice_id>:cursor) order by practice_id limit 100
          """).param("typed",typedEnabled()).param("joint",semantic.jointEnabled()).param("third",semantic.thirdEnabled()).param("t",actor.tenantId()).param("cursor",cursor,java.sql.Types.OTHER).query(UUID.class).list();
      for (UUID id:page) {
        cursor=id;
        Head h;
        try { h=head(actor.tenantId(),id,false); }
        catch (DomainFailure | SecurityException | IllegalArgumentException unreadable) {
          // Nobody can read or confirm it, so the change has nothing to tell it.
          LOG.warn("CSV_CATALOG_NOTICE_SKIPPED practice={} cause={}",id,unreadable.getClass().getSimpleName());
          continue;
        }
        try { invalidate(actor,release,epoch,h); }
        catch (DomainFailure | SecurityException | IllegalArgumentException refused) {
          // The others are told now. The sender repeats the notice for this one.
          if (delayed==null) delayed=refused;
        }
      }
      if (page.size()<100) break;
    } while (true);
    if (delayed!=null) throw delayed;
  }

  private void invalidate(PrincipalContext actor,RowSemantic.Release release,long epoch,Head h) {
    if (h.pin()==null || h.phase().closed() || release.matches(h.pin())) return;
    if (termPublication(h) || requestedTargets(h).isPresent()) return;
    if (h.meaning()!=null && Set.of(Phase.VERIFYING,Phase.IN_REVIEW,Phase.PASS).contains(h.phase())) {
      tx.executeWithoutResult(status->{
        var current=lock(h);
        authorize(actor,RowModelService.INVALIDATE,current.sourceId(),"COMMAND");
        if (catalogEpoch(h.tenant(),true)!=epoch) throw stale();
        requestRefresh(current);
      });
      return;
    }
    if (!release.equals(catalog(h))) throw stale();
    if (h.phase()==Phase.IN_REVIEW && reviewBindingsMatch(h,release)) return;
    tx.executeWithoutResult(status->{
      var current=lock(h);
      if (catalogEpoch(current.tenant(),true)!=epoch) throw stale();
      authorize(actor,RowModelService.INVALIDATE,current.sourceId(),"COMMAND");
      var pin=current.pin().deepCopy().put("version",current.pinVersion()+1);
      savePin(h.id(),pin,release);
      String correction=null;
      if (current.phase()==Phase.IN_REVIEW) {
        db.sql("update ouf_onboarding.approval_challenge set status='INVALIDATED' where challenge_id=:c and status='CREATED'")
            .param("c",current.challenge()).update();
        correction=termCorrection(Map.of());
      }
      advance(current.id(),current,Phase.STALE,correction,true);
    });
  }

  private JsonNode feedback(UUID challenge) {
    return db.sql("""
        select jsonb_build_object('notes',review_feedback)::text from ouf_onboarding.approval_decision
        where challenge_id=:c and review_outcome='CHANGES_REQUESTED'
        """).param("c",challenge).query(String.class).optional().map(s->document(s).path("notes")).orElse(JSON.createArrayNode());
  }

  private ObjectNode publishedTerms(Head h) {
    var terms=new RowCsvTerms(h.model(),h.pin(),localKeyEnabled());
    return terms.configuration(semantic.terms(h.tenant(),terms.request()));
  }

  private String configuration(Head h) { return configuration(h,h.terms()); }

  private String configuration(Head h,ObjectNode terms) {
    return configuration(h,terms,h.pin());
  }

  private String configuration(Head h,ObjectNode terms,ObjectNode pin) {
    // The pinned owner profile covers confirmations that do not need another storage read.
    require(h.source().equals(h.model().get("source")),RowCsvReaderProofs.MISMATCH);
    RowModel.csvCounts(h.source());
    if (h.proofs()!=null) RowDraft.readers(h.model(),h.proofs());
    else RowCsvReaderBinding.requireUntyped(h.model());
    var config=JSON.createObjectNode().put("batchId",h.batch()).put("receiptRef",h.receipt().toString());
    config.set("pin",pin);
    config.set("model",h.model());
    if (terms!=null) config.set("configuration",terms);
    RowCsvRows.bind(config,h.choices(),h.rowsHash());
    bindVersion(config,h.id(),h.model(),h.opening());
    return hash(config);
  }

  private Head readable(PrincipalContext actor,String source,UUID id) {
    var h=head(actor.tenantId(),id,false,true);
    h.owner(actor);
    if (!source.equals(h.sourceId())) throw new SecurityException();
    return h;
  }

  /** Nothing is renewed for a caller who sees only the state. */
  ManagedMcpObservation.State state(PrincipalContext actor,String source,UUID id) {
    return (ManagedMcpObservation.State)progress(readable(actor,source,id)).get("workflowState");
  }

  /** The latest version of a source. This reading never asked for the analysis: without its mandate it tells only the state. */
  Map<String,Object> latest(PrincipalContext actor,String source,UUID id) {
    var h=readable(actor,source,id);
    if (h.meaning()!=null && !h.withdrawn()) {
      try { mandate(h,h.batch()); }
      catch (SecurityException lost) { return CsvPracticeState.summary(progress(h)); }
    }
    return read(actor,source,id);
  }

  Map<String,Object> read(PrincipalContext actor,String source,UUID id) {
    var h=readable(actor,source,id);
    if (h.withdrawn() || h.phase()==Phase.CURRENT) {
      var result=progress(h);
      if(referencesEnabled) result.put("referenceReviewPending",false);
      return result;
    }
    if (h.meaning()!=null) {
      mandate(h,h.batch());
      h=replaceExpired(h);
    }
    var out=new LinkedHashMap<>(progress(h));
    if(referencesEnabled) out.put("referenceReviewPending",referencePending(h));
    var current=h;
    rowTotals(h).ifPresent(t->out.put(RowCsvRowOutcome.FIELD,t.decision(current)));
    refusedRows(h).ifPresent(r->{
      var url=ThsPublicOrigin.base(origin)+"/trusted-human/onboarding/?practice="+id;
      out.put(RowCsvRowOutcome.FIELD,new RowCsvRowOutcome.Decision(r.basis(),r.outcome(),url));
      if (r.outcome().required("entered").asInt()==0 && r.versions().isEmpty())
        out.put("next",SourceApiNext.blocked(RowCsvRows.ALL,"HUMAN_THS",List.of(),"Controlla nella scheda THS le righe in quarantena."));
    });
    if (h.meaning()==null) return out;
    out.put("meaningReview",snapshot(h).summary(h.meaning().offers()));
    if (h.phase()==Phase.IN_REVIEW && out.containsKey("challengeId") && h.receipt()!=null)
      CsvReviewRenewal.find(db,h.id(),h.revision(),h.version(),h.challenge())
          .ifPresent(origin->out.put("reviewRenewal",origin));
    var targets=requestedTargets(h);
    if(targets.isPresent()) {
      out.put("meaningTargets",targets.get());
      return out;
    }
    var change=meanings.change(id,h.revision(),h.meaning());
    if (change.isPresent()) out.put("meaningChange",change.get());
    else meanings.refresh(id,h.revision(),h.meaning()).ifPresent(refresh->out.put("meaningRefresh",refresh));
    return out;
  }

  /** An attempt still running, or never answered, is not yet a failure of the service. */
  private static boolean failed(String cause) { return !"SOURCE_OUTCOME_UNKNOWN".equals(cause); }

  private Map<String,Object> progress(Head h) {
    var csv=continuation(h);
    var out=csv.result(RowCsvExecution.publicState(h.pin()==null?"HELD":h.phase().name()));
    out.put("lockVersion",h.version());
    var state=describe(h,csv,out);
    CsvContinuation.finish(out,state);
    return state.observe(out);
  }

  private CsvPracticeState describe(Head h,CsvContinuation csv,Map<String,Object> out) {
    if (h.meaning()==null && h.warnings()!=null)
      accessRevision(h.id(),h.revision(),true).ifPresent(value->out.put("accessRevision",value));
    if (h.withdrawn()) {
      // The mandate is not asked here: nothing of the analysis is told.
      if (resumed(h.id())) {
        String message="Un’analisi più recente dello stesso file ha preso il posto di questa. Continua da quella.";
        out.put("state","HELD");
        out.put("message",message);
        out.put("next",SourceApiNext.blocked("CSV_PRACTICE_RESUMED","AGENT",List.of(),message));
        return CsvPracticeState.REVOKED;
      }
      if (h.phase()==Phase.REJECTED) {
        out.put("next",rejected());
        return CsvPracticeState.REJECTED;
      }
      var withdrawal=h.phase()==Phase.APPROVED?execution.withdrawal(h.id()):Optional.<Boolean>empty();
      if (withdrawal.isPresent()) return RowCsvExecution.withdrawn(withdrawal.get(),out);
      var expiry=files.expiry(List.of(h.asset())).getOrDefault(h.asset(),Map.of());
      var next="EXPIRED".equals(expiry.get("phase"))
          ?SourceApiNext.blocked("CSV_FILE_EXPIRED","AGENT",List.of(),(String)expiry.get("note")):RowCsvExecution.revoked();
      out.put("state","HELD");
      out.put("message",next.get("userMessage"));
      out.put("next",next);
      return CsvPracticeState.REVOKED;
    }
    if (h.phase()==Phase.CURRENT) {
      out.put("message",ALREADY_CURRENT);
      out.put("next",SourceApiConversation.done("CSV_ALREADY_CURRENT",ALREADY_CURRENT,"SUCCEEDED"));
      return CsvPracticeState.CURRENT;
    }
    vocabularyRefusal(h).ifPresent(refusal->{
      var known=JSON.createObjectNode().put("revision",refusal.revision()).put("basisHash",refusal.basis());
      known.set("columns",JSON.valueToTree(refusal.columns()));
      out.put("vocabularyRefusal",known);
    });

    if (h.receipt()!=null && h.phase()!=Phase.STALE && h.phase()!=Phase.DRAFT) {
      out.put("configurationHash",configuration(h));
      if (CodelistPractice.present(h.model()) && files.confirmed(h.asset(),h.source().at("/projection/header"))) out.put(codes(h)?"codelistSummaries":"codelists",CodelistChatProjection.vocabularies(codelists(h),h.model()));
    }
    if (h.phase()==Phase.CHANGES_REQUESTED) {
      out.put("changesRequested",true);
      if(requestedTargets(h).isEmpty()) out.put("reviewFeedback",CodelistChatProjection.feedback(feedback(h.challenge())));
    }
    if (duplicate(h)) {
      // No card and no link to one. The earlier practice can still be withdrawn: nothing is recorded here.
      if (h.phase().awaitsPerson()) out.put("state","HELD");
      var next=execution.duplicate();
      if(publishedData && visibilityEnabled) execution.previousPublication(h.id()).ifPresent(id->{
        var previous=head(h.tenant(),id,false);
        out.putAll(visibility(previous));
      });
      out.put("message",next.get("userMessage"));
      out.put("next",next);
      return CsvPracticeState.REPLACED;
    }
    switch (h.phase()) {
      case VERIFYING -> out.put("next",csv.verification());
      case PASS -> out.put("next",prepareStep(h.id(),h.sourceId(),h.batch(),h.unit(),h.version(),"pass",
          "Prepara la scheda della tabella verificata."));
      case REJECTED -> out.put("next",rejected());
      case DRAFT, CHANGES_REQUESTED, BLOCKED, STALE -> out.put("next",SourceApiNext.blocked(
          "CSV_PROPOSAL_REQUIRED","AGENT",List.of(),"Prepara la proposta per questa pratica dopo aver verificato le colonne."));
      case IN_REVIEW, APPROVED, CURRENT -> { /* The card or the execution supplies the step. */ }
    }
    if (h.phase()==Phase.VERIFYING) recovery.waiting(h.tenant(),h.id(),h.revision()).ifPresent(wait->{
      String message=RowCsvExecution.waiting("SOURCE_ADMISSION_DENIED".equals(wait.code())?"ACCESS":"SERVICE",wait.since(),wait.next());
      // The caller tells a check in progress from the wait for a service that has already failed once.
      var next=SourceApiNext.step("POLL",failed(wait.code())?"CSV_SERVICE_WAIT":"CSV_VERIFYING",message);
      next.put("tool","source.onboarding.read");
      next.put("arguments",Map.of("sourceId",h.sourceId(),"onboardingVersionId",h.id().toString()));
      next.put("terminalStates",List.of("VERIFIED","BLOCKED","STALE"));
      next.put("pollAfterSeconds",Math.max(5,Math.min(900,Duration.between(Instant.now(),wait.next()).toSeconds())));
      next.put("deadline",wait.next().plusSeconds(900).toString());
      out.put("message",message);
      out.put("next",next);
    });
    if (h.opening()!=null && versions!=null && h.phase()==Phase.PASS)
      comparison(h,out,versions.status(h.id(),h.revision()).orElse(null));
    if(h.correction()!=null) {
      String message=RowCsvCorrection.fromStored(h.correction()).message;
      String code=RowCsvCorrection.REQUIRED, instruction=null;
      if (h.refusal()!=null) {
        code=h.refusal();
        message=RowRefusal.message(code);
        instruction=RowRefusal.instruction(code);
      } else if (h.correction().startsWith("{")) {
        out.put("humanReviewPending",false);
        message="Occorre verificare di nuovo i termini del catalogo.";
        code="CSV_REVIEW_TERMS_BLOCKED";
      }
      out.put("message",message);
      out.put("next","CSV_REVIEW_TERMS_BLOCKED".equals(code)
          ? SourceApiConversation.input(code,"semantic.discovery.request",message)
          : SourceApiNext.blocked(code,"AGENT",List.of(),instruction==null?message:instruction));
    }
    if (h.phase()==Phase.IN_REVIEW) {
      boolean renewable=h.expired() && Set.of("CREATED","EXPIRED").contains(h.challengeStatus());
      boolean pending=!h.expired() && "CREATED".equals(h.challengeStatus());
      out.put("humanReviewPending",pending);
      out.put("challengeRenewable",renewable);
      out.put("challengeExpired",h.expired());
      out.put("expiresAt",h.expiresAt().toString());
      if (h.termWait()!=null) {
        String message="La verifica dei termini è in attesa. Aggiorna la scheda nella THS quando il registro risponde.";
        String code="CSV_REVIEW_TERMS_WAITING";
        out.put("termVerificationWaiting",true);
        out.put("termVerificationPending",true);
        out.put("humanReviewPending",false);
        out.put("challengeRenewable",false);
        out.put("message",message);
        if (pending) {
          out.put("next",SourceApiConversation.waitStep(Map.of("reviewUrl",reviewUrl(h),"expiresAt",out.get("expiresAt"),
              "practiceRef",h.id().toString()),"RECHECK",code,message));
        } else {
          out.put("reviewVerificationUrl",reviewUrl(h));
          out.put("next",SourceApiNext.blocked(code,"HUMAN_THS",List.of(),message));
        }
      } else if (renewable) {
        out.put("next",renewStep(h.id(),h.sourceId(),h.batch(),h.unit(),h.version(),h.challenge()));
      } else if (pending) {
        out.put("challengeId",h.challenge());
        out.put("reviewUrl",reviewUrl(h));
        // The card stays open: other choices, or a larger lot, make it approvable again.
        var reason=excess(h).map(RowCsvCapacity.Excess::message);
        reason.ifPresent(message->out.put("message",message));
        out.put("next",SourceApiConversation.waitStep(Map.of("reviewUrl",out.get("reviewUrl"),"expiresAt",out.get("expiresAt"),
            "practiceRef",h.id().toString()),"APPROVE_OR_REJECT",reason.isPresent()?RowCsvCapacity.EXCEEDED:"SOURCE_REVIEW",
            reason.orElse("Esamina la tabella nella THS. Con «Approva e pubblica» avvii subito la pubblicazione.")));
      }
      if (h.opening()!=null && versions!=null)
        versions.status(h.id(),h.revision()).filter(state->CsvVersions.ended(state)!=null).ifPresent(state->comparison(h,out,state));
    }
    if (h.phase()!=Phase.APPROVED) return CsvPracticeState.of(h.phase());
    var state=execution.progress(h.id(),out,h.model());
    if(publishedData && visibilityEnabled && state==CsvPracticeState.REPLACED && "DUPLICATE".equals(
        db.sql("select coalesce(incident,'') from ouf_onboarding.csv_execution where practice_id=:p")
            .param("p",h.id()).query(String.class).optional().orElse("")))
      execution.previousPublication(h.id()).ifPresent(id->out.putAll(visibility(head(h.tenant(),id,false))));
    if (state==CsvPracticeState.PUBLISHED && anomalies(out)) {
      var receipt=(UUID)out.get("outcomeReceiptRef");
      CsvContinuation.anomalies(out,reviewUrl(h),anomaliesReviewed(h,receipt));
    }
    if (publishedData && state==CsvPracticeState.PUBLISHED) {
      out.put("publishedDataUrl",publishedDataUrl(h));
      out.putAll(visibility(h));
    }
    return state;
  }

  private static Map<String,Object> rejected() {
    return SourceApiConversation.done("CSV_REJECTED","La persona ha rifiutato la proposta.","REJECTED_BY_HUMAN");
  }

  private static boolean anomalies(Map<String,Object> out) {
    return out.get("loadOutcome") instanceof RowCsvExecution.LoadOutcome load
        && (load.hasAnomalies() || load.hasUnreadable() || Boolean.TRUE.equals(load.hasPending()));
  }

  private boolean anomaliesReviewed(Head h,UUID receipt) {
    return db.sql("""
        select exists(select from ouf_onboarding.csv_anomaly_review
          where practice_id=:p and revision=:r and challenge_id=:c and receipt_id=:lot)
        """).param("p",h.id()).param("r",h.revision()).param("c",h.challenge()).param("lot",receipt)
        .query(Boolean.class).single();
  }

  /** The HUMAN accepts continuing with this visible lot. Its anomalies and UDP decisions are untouched. */
  Map<String,Object> continueVisible(PrincipalContext actor,UUID challenge,UUID id,int version,int revision,UUID receipt) {
    if (!mcp.isBlank() && mcp.equals(actor.servicePrincipalId())) throw new SecurityException();
    var before=reviewing(actor,challenge,id);
    if (before.phase()!=Phase.APPROVED || !"CONFIRMED".equals(before.challengeStatus())
        || version!=before.version() || revision!=before.revision()) throw staleCard();
    readFile(before,bytes->{ RowCsvChecked.requireOriginal(before.source(),bytes); return true; });
    return tx.execute(status->{
      var current=lock(before);
      current.owner(actor);
      authorize(actor,RowModelService.REVIEW,current.sourceId(),"COMMAND");
      if (!challenge.equals(current.challenge()) || !"CONFIRMED".equals(current.challengeStatus())
          || current.revision()!=revision || current.phase()!=Phase.APPROVED) throw staleCard();
      var lot=db.sql("""
          select receipt_id from ouf_onboarding.csv_execution
          where practice_id=:p and challenge_id=:c and phase='VISIBLE' and incident is null for update
          """).param("p",id).param("c",challenge).query(UUID.class).optional().orElseThrow(RowCsvPractice::staleCard);
      if (!receipt.equals(lot)) throw staleCard();
      var out=progress(current);
      if (out.get("workflowState")!=ManagedMcpObservation.State.ACTIVE || !anomalies(out)
          || !receipt.equals(out.get("outcomeReceiptRef"))) throw staleCard();
      db.sql("""
          insert into ouf_onboarding.csv_anomaly_review(practice_id,revision,challenge_id,receipt_id,actor_subject)
          values(:p,:r,:c,:lot,:actor) on conflict(practice_id) do nothing
          """).param("p",id).param("r",revision).param("c",challenge).param("lot",receipt)
          .param("actor",actor.subjectId()).update();
      if (!anomaliesReviewed(current,receipt)) throw staleCard();
      return Map.of("practiceRef",id,"revision",revision,"outcomeReceiptRef",receipt,"anomalyReviewPending",false);
    });
  }

  private String comparisonUrl(Head h,boolean rename) {
    return ThsPublicOrigin.base(origin)+"/trusted-human/onboarding/?view="+(rename?"rename":"csv-version")
        +"&practice="+h.id()+"&revision="+h.revision();
  }

  private String reviewUrl(Head h) {
    return ThsPublicOrigin.base(origin)+"/trusted-human/onboarding/?challenge="+h.challenge();
  }

  static Map<String,Object> renewStep(UUID id,String source,String batch,SourceUnitProfiles.Reference unit,int version,UUID expired) {
    return prepareStep(id,source,batch,unit,version,String.valueOf(expired),"La scheda è scaduta. Prepara una nuova scheda per la stessa tabella.");
  }

  private static Map<String,Object> prepareStep(UUID id,String source,String batch,SourceUnitProfiles.Reference unit,int version,
                                                String reason,String message) {
    var key=UUID.nameUUIDFromBytes(("csv-review:"+id+":"+version+":"+reason).getBytes(StandardCharsets.UTF_8));
    return SourceApiConversation.call("source.onboarding.review.prepare",
        Map.of("sourceId",source,"onboardingVersionId",id.toString(),"analysisId",batch,"unitProfileRef",unit.asMap(),
            "expectedVersion",version,"commandKey",key.toString()),
        "PREPARE_SOURCE_REVIEW",message);
  }

  // No second, weaker selection query for the continuation or the delivery queues.
  void approved(String tenant,UUID id,String source,boolean lock) {
    var h=head(tenant,id,lock);
    if(h.phase()!=Phase.APPROVED || !"CONFIRMED".equals(h.challengeStatus()) || !source.equals(h.sourceId())
        || h.batch()==null || !h.source().equals(h.model().get("source"))) throw new SecurityException();
    var decisions=db.sql("""
          select x.practice_id,d.csv_open_links_v1 links,d.config_revision revision,d.target_hash target,
            d.challenge_id challenge,d.decision_id decision,%s
          from ouf_onboarding.csv_execution x
          join ouf_onboarding.approval_decision d using(challenge_id)
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=x.practice_id
          where x.practice_id=:p and x.challenge_id=:c and d.decision='APPROVE'
            and (d.consent_until is null or d.consent_until>clock_timestamp())
            and d.onboarding_version_id=x.practice_id and d.actor_subject=:owner
            and d.config_revision=:rev and d.target_hash=:hash and v.state in ('DRAFT','ACTIVE')
          """.formatted(RowCsvFrozen.VERSION)).param("p",id).param("c",h.challenge()).param("owner",h.subject()).param("rev",h.version()-1)
        .param("hash",configuration(h)).query().listOfRows();
    if(decisions.stream().noneMatch(this::decided)) throw new SecurityException();
  }

  /** Whether the candidate, when there is one, is that of the decision: same policy, same choice on the links. */
  private boolean decided(Map<String,Object> decision) {
    var links=(Boolean)decision.get("links");
    if(links!=null && !linksEnabled()) return false;
    if(decision.get("candidate_version")==null) return true;
    var candidate=RowCsvFrozen.view(db,readings,decision).document();
    return candidate.at("/mapping/authorityPolicyRef").isTextual() && candidate.at("/mapping/authorityPolicyRef").textValue().equals(policy)
        && chosen(candidate.at("/mapping/openLinksV1"),links) && chosen(candidate.at("/evidence/thsApproval/openLinksV1"),links)
        && (links==null || Map.of("/mapping/onboardingVersionId","practice_id","/mapping/configRevision","revision",
            "/mapping/configurationHash","target","/evidence/nativeDecision/challengeId","challenge",
            "/evidence/thsApproval/decisionId","decision").entrySet().stream()
            .allMatch(pin->candidate.at(pin.getKey()).asText().equals(decision.get(pin.getValue()).toString())));
  }

  private static boolean chosen(com.fasterxml.jackson.databind.JsonNode pinned,Boolean links) {
    return links==null?pinned.isMissingNode():pinned.isBoolean() && links.equals(pinned.booleanValue());
  }

  String policy() { return policy; }
  String environment() { return environment; }

  private String rehearse(Head h,ObjectNode terms,UUID challenge,UUID decision,int version,
                          RowControlGateway.PreflightRoute route,boolean links) {
    var manifest=db.sql("select manifest from ouf_onboarding.csv_receipt where receipt_id=:r")
        .param("r",h.receipt()).query(String.class).single();
    var approval=new RowCsvCompiler.Approval(h.id(),challenge,decision,configuration(h,terms),version,
        h.model(),document(manifest),terms,h.pin().required("generation").asText(),h.staging(),Instant.now(),environment,policy,
        h.pin().at("/typedColumns/proofHash").textValue(),
        h.proofs()==null?null:h.proofs().rule(),links,h.choices(),h.rowsHash(),h.number(),
        version(h.id(),h.model(),h.opening()));
    var raw=storage.getObject().get(h.staging());
    if(environment.isBlank()) throw SourceApiService.failure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ROW_COMPATIBILITY",false);
    try {
      var candidate=execution.compile(approval,raw);
      RowCsvGrant.preflight(candidate,route.profile(),approval.time());
      return null;
    } catch(DomainFailure failure) {
      if(!RuntimePublicationEnvelope.TOO_LARGE.equals(failure.code())) throw failure;
      return RowCsvCorrection.ENVELOPE.message;
    } catch(IllegalArgumentException invalid) {
      return switch(String.valueOf(invalid.getMessage())) {
        case "CSV_PREFLIGHT","CSV_PREFLIGHT_EXPIRED","CSV_PREFLIGHT_SIZE" ->
            throw SourceApiService.failure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ROW_COMPATIBILITY",false);
        case "CSV_HASH","CSV_HEADER","CSV_FREQUENCIES","VALUE_EVIDENCE_MISSING" -> throw stale();
        case "CSV_INSTALL_SIZE","CSV_CHECK_SIZE","ROW_SIZE" -> RowCsvCorrection.SIZE.message;
        case "CSV_MULTIPLE_POINTS" -> RowCsvCorrection.POINT.message;
        case "CSV_NATIVE_PROPERTY" -> RowCsvCorrection.PROPERTY.message;
        case "CSV_PROPERTY_DATATYPE_CONFLICT" -> RowCsvCorrection.TYPE.message;
        case "CSV_PROPERTY_RULE_CONFLICT" -> RowCsvCorrection.RULE.message;
        case RowCsvAccess.CONFLICT -> RowCsvCorrection.ACCESS.message;
        default -> RowCsvCorrection.PLAN.message;
      };
    }
  }

  private Map<String,Object> correct(Head h,String reason) {
    if(h.phase()==Phase.IN_REVIEW) db.sql("""
        update ouf_onboarding.approval_challenge set status='INVALIDATED'
        where challenge_id=:c and status in ('CREATED','EXPIRED')
        """).param("c",h.challenge()).update();
    // Invalidate only the executable revision. The catalog and the signed receipt stay intact.
    advance(h.id(),h,Phase.STALE,reason);
    return progress(head(h.tenant(),h.id(),false));
  }

  private record Preview(ObjectNode terms,String problem) {}

  private Preview preview(Head h,UUID challenge) {
    ObjectNode terms;
    try {
      terms=h.phase()==Phase.PASS?publishedTerms(h):h.terms();
    } catch(IllegalArgumentException invalid) {
      // Only local selection errors are correctable. A bad catalog reply must stop the review.
      return switch(String.valueOf(invalid.getMessage())) {
        case "ROW_TERMS_LIMIT" -> new Preview(null,RowCsvCorrection.TERMS.message);
        case "ROW_TERM_KIND" -> new Preview(null,RowCsvCorrection.KIND.message);
        default -> throw invalid;
      };
    }
    return new Preview(terms,rehearse(h,terms,challenge,UUID.randomUUID(),h.version()+1,
        execution.rehearsalRoute(h.tenant(),h.sourceId()),false));
  }

  Map<String,Object> prepare(PrincipalContext actor,Prepare request,String fingerprint) {
    var h=head(actor.tenantId(),request.onboardingVersionId(),false);
    var binding=request.rowModelBinding();
    h.owner(actor);
    if (binding==null || !h.sourceId().equals(request.sourceId()) || !h.unit().equals(request.unitProfileRef())
        || !binding.batchId().equals(h.batch()) || !UUID.fromString(binding.analysisId()).equals(h.analysis())
        || request.executionProposal()!=null || request.candidateAction()!=null) throw stale();
    proposalAuthority(actor,h,h.batch(),true);
    h.phase().check(Phase.IN_REVIEW);
    if (h.receipt()==null) throw stale();
    if (h.opening()!=null && h.phase()==Phase.PASS && request.expectedVersion()==h.version()) {
      version(h.id(),null,h.opening()); // Refuses the practice when the switch is off.
      var waiting=comparing(h);
      if (waiting!=null) return waiting;
    }
    ensureSize(h);
    var challenge=UUID.randomUUID();
    var preview=request.expectedVersion()==h.version() && h.termWait()==null?preview(h,challenge):null;
    long epoch=catalogEpoch(h.tenant(),false);
    live(h);
    return tx.execute(status->{
      var current=lock(h);
      proposalAuthority(actor,current,current.batch(),true);
      var past=db.sql("select request_hash from ouf_onboarding.csv_review where tenant_id=:t and subject_id=:s and command_key=:k")
          .param("t",h.tenant()).param("s",h.subject()).param("k",request.commandKey()).query(String.class).optional();
      if (past.isPresent()) {
        if (!past.get().equals(fingerprint) || h.phase()!=Phase.IN_REVIEW || request.expectedVersion()+1!=h.version())
          throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
        return progress(current);
      }
      if (preview==null || current.termWait()!=null) throw stale();
      if (duplicate(current)) return progress(current);
      if(preview.problem()!=null && h.phase()==Phase.PASS) return correct(current,preview.problem());
      var terms=preview.terms();
      if (current.phase()==Phase.IN_REVIEW) {
        if (!h.expired() || !Objects.equals(terms,current.terms())) throw stale();
        expireChallenge(current);
        // The replacement is one IN_REVIEW transition, on the same verified revision.
      }
      if(preview.problem()!=null) return correct(current,preview.problem());
      saveReview(current,challenge,terms,request.commandKey(),fingerprint);
      if (current.phase()==Phase.PASS) checkVerifiedSelection(current,epoch);
      return progress(head(h.tenant(),h.id(),false));
    });
  }

  private void saveReview(Head h,UUID challenge,ObjectNode terms,String key,String fingerprint) {
    saveReview(h,challenge,terms,key,fingerprint,h.pin());
  }

  private void saveReview(Head h,UUID challenge,ObjectNode terms,String key,String fingerprint,ObjectNode pin) {
    var reviewLifetime=ReviewCardLifetime.checked(ttl);
    db.sql("""
        insert into ouf_onboarding.approval_challenge(challenge_id,onboarding_version_id,source_id,configuration_hash,
          status,expires_at,config_revision) values(:c,:p,:s,:h,'CREATED',:e,:v)
        """).param("c",challenge).param("p",h.id()).param("s",h.sourceId()).param("h",configuration(h,terms,pin))
        .param("e",OffsetDateTime.now(ZoneOffset.UTC).plus(reviewLifetime)).param("v",h.version()+1).update();
    if (db.sql("""
        insert into ouf_onboarding.csv_review(practice_id,revision,challenge_id,tenant_id,subject_id,command_key,request_hash,
            review_version,term_configuration)
        values(:p,:r,:c,:t,:s,:k,:h,:v,:terms) on conflict do nothing
        """).param("p",h.id()).param("r",h.revision()).param("c",challenge).param("t",h.tenant())
        .param("v",h.version()+1).param("terms",canonical(terms))
        .param("s",h.subject()).param("k",key).param("h",fingerprint).update()!=1) throw stale();
    if(h.phase()==Phase.CHANGES_REQUESTED && key.startsWith("target-stop:"))
      advance(h.id(),h,Phase.IN_REVIEW,null,!pin.equals(h.pin()),true);
    else advance(h,Phase.IN_REVIEW);
    if(h.meaning()!=null && h.phase()==Phase.PASS) db.sql("""
        update ouf_onboarding.csv_term_plan set state='DONE',version=version+1,
            document=document || jsonb_build_object('state','DONE','replacementChallengeId',cast(:c as text))
        where practice_id=:p and state='REFRESHING' and jsonb_exists(document,'meaningTargets')
          and (document->>'originRevision')::int < :revision
        """).param("p",h.id()).param("c",challenge).param("revision",h.revision()).update();
  }

  private ObjectNode savedProposals(Head h) {
    return document(db.sql("""
        select codelist_proposals from ouf_onboarding.csv_revision where practice_id=:p and revision=:r
        """).param("p",h.id()).param("r",h.revision()).query((r,i)->Optional.ofNullable(r.getString(1))).single().orElse(null)); // No vocabulary, no proposals.
  }

  private String proposalHash(Head h) {
    return db.sql("select proposal_hash from ouf_onboarding.csv_revision where practice_id=:p and revision=:r and proposal_hash is not null")
        .param("p",h.id()).param("r",h.revision()).query(String.class).optional().orElseThrow(RowModelArchive::stale);
  }

  private void saveRevision(Head h,UUID key,String digest,ObjectNode basis,String evidence,ObjectNode warnings,int pinVersion,Integer readerRevision,String proposalHash,JsonNode proposals,CsvMeaningHistory.Plan meaning) {
    if (db.sql("""
        insert into ouf_onboarding.csv_revision(practice_id,revision,expected_version,pin_version,tenant_id,issuer,
            subject_id,command_key,request_hash,basis,evidence_hash,personal_warnings,reader_revision,reader_scope,proposal_hash,codelist_proposals,
            meaning_offers,meaning_basis,meaning_origin,meaning_references)
            values(:p,:r,:v,:pin,:t,:i,:s,:k,:h,:b,:e,:warnings,:reader,:scope,:proposal,:proposals,:offers,:wire,:origin,:refs)
        on conflict do nothing
        """).param("p",h.id()).param("r",h.revision()+1).param("v",h.version()+1).param("pin",pinVersion)
        .param("t",h.tenant()).param("i",h.issuer()).param("s",h.subject()).param("k",key)
        .param("reader",readerRevision,java.sql.Types.INTEGER)
        .param("scope",readerRevision==null?null:RowCsvReaderBinding.scope(h.tenant(),h.id(),h.version()+1),java.sql.Types.VARCHAR)
        .param("proposal",proposalHash,java.sql.Types.VARCHAR)
        .param("proposals",proposals==null?null:canonical(proposals),java.sql.Types.VARCHAR)
        .param("offers",meaning==null?null:canonical(meaning.offers()),java.sql.Types.VARCHAR)
        .param("refs",meaning==null?null:canonical(meaning.references()),java.sql.Types.VARCHAR)
        .param("wire",meaning==null?null:canonical(meaning.basis()),java.sql.Types.VARCHAR)
        .param("origin",meaning==null?null:meaning.origin(),java.sql.Types.INTEGER)
        .param("warnings",warnings==null?null:canonical(warnings),java.sql.Types.VARCHAR)
        .param("h",digest).param("b",canonical(basis)).param("e",evidence).update()!=1) throw stale();
  }

  Optional<ObjectNode> accessRevision(UUID practice,int revision,boolean proposal) {
    return db.sql("""
        select jsonb_build_object('originRevision',a.origin_revision,
          'originBasisHash',case when :proposal then o.proposal_hash else a.origin_basis_hash end,
          'openOrdinals',a.open_ordinals)::text from ouf_onboarding.csv_access_command a
        join ouf_onboarding.csv_revision o on o.practice_id=a.practice_id and o.revision=a.origin_revision
        where a.practice_id=:p and a.revision=:r and a.revision>a.from_revision
        """).param("p",practice).param("r",revision).param("proposal",proposal)
        .query(String.class).optional().map(RowCsvPractice::document);
  }

  String accessProposalHash(UUID practice,JsonNode origin,RowCsvAccess.Command cmd,ObjectNode next) {
    return db.sql("""
        select o.basis,o.proposal_hash,p.proposal_hash,o.codelist_proposals from ouf_onboarding.csv_revision o
        left join ouf_onboarding.csv_revision p on p.practice_id=o.practice_id and p.revision=o.revision-1
        where o.practice_id=:p and o.revision=:r
        """).param("p",practice).param("r",origin.required("originRevision").intValue())
        .query((row,i)->{
          var basis=document(row.getString(1));
          require(hash(basis).equals(origin.path("originBasisHash").asText()),"CODELIST_PIN");
          return RowCsvAccess.proposalHash(basis,row.getString(2),row.getString(3),cmd,next,document(row.getString(4)));
        }).optional().orElseThrow(RowModelArchive::stale);
  }

  // The receipt and replacement challenge commit together. The same pinned term set
  // is checked again by the THS and at confirmation, before any execution.
  private void prepareReplacementReview(Head verifying) {
    var previous=replacing(verifying);
    if (previous.isEmpty()) return;
    var passed=head(verifying.tenant(),verifying.id(),true);
    if (passed.phase()!=Phase.PASS || passed.version()!=verifying.version()+1) throw stale();
    replacementReview(passed,previous.getFirst());
  }

  /** The person has changed an answer and the page waits: the next card opens as soon as the differences are known. */
  private Head followComparison(Head h) {
    if (h.opening()==null || versions==null || h.phase()!=Phase.PASS || replacing(h).isEmpty()) return h;
    if (comparing(h)!=null) {
      var now=head(h.tenant(),h.id(),false);
      if (now.phase()!=Phase.PASS || versions.status(h.id(),h.revision()).map(CsvVersions::ended).isPresent()) return now;
      throw refreshing();
    }
    long epoch=catalogEpoch(h.tenant(),false);
    if (h.meaning()!=null && CsvVersions.replaces(h.opening())) live(h);
    return tx.execute(status->{
      db.sql("select lock_version from ouf_onboarding.onboarding_version where onboarding_version_id=:p for update")
          .param("p",h.id()).query(Integer.class).single();
      var passed=head(h.tenant(),h.id(),true);
      if (passed.phase()==Phase.PASS && passed.version()==h.version()) {
        replacementReview(passed,replacing(passed).getFirst());
        checkVerifiedSelection(passed,epoch);
      }
      return head(h.tenant(),h.id(),false);
    });
  }

  // A row change may carry every confirmed column into a new revision. Resolve it before exposing the new card.
  private void checkVerifiedSelection(Head passed,long epoch) {
    if (passed.meaning()==null || !CsvVersions.replaces(passed.opening()) || passed.revision()==passed.meaning().origin()) return;
    var review=head(passed.tenant(),passed.id(),true);
    var selection=snapshot(review);
    if (selection.settled() && alreadyCurrent(review,review.meaning().basis(),selection.choices())) {
      mandate(review,review.batch());
      invalidateSelection(review,configuration(review),epoch);
      advance(review,Phase.CURRENT);
    }
  }

  /** The command of the person that opened this revision, with the terms of the card that it replaces. */
  private List<Map<String,Object>> replacing(Head verifying) {
    return db.sql("""
        select a.command_key,a.request_hash,w.term_configuration,'access:' prefix
          from ouf_onboarding.csv_access_command a join ouf_onboarding.csv_review w
            on w.challenge_id=a.challenge_id and w.practice_id=a.practice_id and w.revision=a.from_revision
          where a.practice_id=:p and a.revision=:r and a.revision>a.from_revision
        union all
        select r.command_key,r.request_hash,v.term_configuration,'meanings:' prefix
          from ouf_onboarding.csv_revision r join ouf_onboarding.csv_meaning_verification v using(practice_id,revision)
          where r.practice_id=:p and r.revision=:r
        """).param("p",verifying.id()).param("r",verifying.revision()).query().listOfRows();
  }

  private void replacementReview(Head passed,Map<String,Object> entry) {
    if (passed.meaning()==null && (CodelistPractice.present(passed.basis()) || localKeyEnabled() && RowLocalKey.present(passed.basis()))) {
      var access=accessRevision(passed.id(),passed.revision(),false).orElseThrow(RowModelArchive::stale);
      var origin=db.sql("select basis from ouf_onboarding.csv_revision where practice_id=:p and revision=:r")
          .param("p",passed.id()).param("r",access.required("originRevision").intValue()).query(String.class).single();
      RowCsvAccess.checkRevision(document(origin),access,passed.basis());
    }
    var terms=document((String)entry.get("term_configuration"));
    var set=passed.pin().at("/catalog/publicationSetId").textValue();
    for (var binding:terms.required("semanticReferenceBindings"))
      ((ObjectNode)binding).put("publicationSetId",set);
    saveReview(passed,UUID.randomUUID(),terms,
        (String)entry.get("prefix")+entry.get("command_key"),(String)entry.get("request_hash"));
  }

  private static DomainFailure meaningRequired() {
    return SourceApiConversation.conflict(RowCsvMeanings.REQUIRED);
  }

  private static DomainFailure invalidOffers() {
    return new DomainFailure(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
        RowCsvMeanings.INVALID,RowCsvMeanings.INVALID);
  }

  private CsvMeaningHistory.Plan offers(Head h,ObjectNode base,JsonNode offers) {
    if (offers==null) return null;
    try {
      RowCsvMeanings.validate(base,offers,h.proofs());
      for (var col:offers.get("columns")) for (var option:col.get("options")) {
        var proposal=option.at("/leaf/codelist");
        if (proposal.isMissingNode()) continue;
        var contract=h.selection()==null?CodelistPractice.PROPOSAL:
            CodelistProfiles.third(h.selection())?CodelistCsvV2.PROPOSAL3:CodelistCsvV2.PROPOSAL;
        require(contract.equals(proposal.path("contract").asText()) && h.pin().has("extensions"),RowCsvMeanings.INVALID);
      }
      var release=new RowSemantic.Release(h.pin().get("catalog"),h.pin().get("generation"));
      var references=CsvMeaningCatalog.capture(offers,release,request->semantic.terms(h.tenant(),request));
      return new CsvMeaningHistory.Plan((ObjectNode)offers,base.deepCopy(),h.revision()+1,references);
    } catch (IllegalArgumentException | NullPointerException malformed) {
      throw invalidOffers();
    }
  }

  private CsvMeaningHistory.Snapshot snapshot(Head h) {
    boolean passed=h.model()!=null && "PASS".equals(h.model().at("/result/status").asText())
        && (h.phase()==Phase.IN_REVIEW || h.phase()==Phase.APPROVED);
    var snapshot=meanings.snapshot(h.id(),h.revision(),h.version(),h.meaning(),passed);
    if (!passed || h.phase()!=Phase.IN_REVIEW || h.warnings()==null) return snapshot;
    // A column opened when its values were recognized may have a warning now: the person has not seen it yet.
    var warnings=personal(h);
    var header=h.basis().at("/source/projection/header");
    var kept=JSON.createArrayNode();
    for (var c:snapshot.choices())
      if (!c.path("open").asBoolean() || c.path("checked").asBoolean()
          || !warnings.has(header.path(c.get("ordinal").intValue()).asText())) kept.add(c);
    return kept.size()==snapshot.choices().size()?snapshot:new CsvMeaningHistory.Snapshot(CsvMeaningHistory.State.UNCONFIRMED,kept);
  }

  /** The warnings of a revision, read with the official lists that its own verification compared. */
  private ObjectNode personal(Head h) { return personal(h.id(),h.warnings(),h.model()); }

  private ObjectNode personal(UUID practice,ObjectNode warnings,ObjectNode model) {
    return warnings==null || model==null || !RowCsvAccess.names(warnings) ? warnings
        : RowCsvAccess.unrecognized(warnings,CodelistReview.summaries(db,practice,model));
  }

  private Head reviewOwner(PrincipalContext actor,UUID id) {
    RowCsvAccess.authority(columnAccess,actor.actorType()==PrincipalContext.ActorType.HUMAN
        && !mcp.equals(actor.servicePrincipalId()));
    var before=head(actor.tenantId(),id,false);
    before.owner(actor);
    if (!before.eligible() || before.warnings()==null) throw new SecurityException();
    authorize(actor,RowModelService.REVIEW,before.sourceId(),"COMMAND");
    mandate(before,before.batch());
    return before;
  }

  private Map<String,Object> replaySelection(Head h,RowCsvAccess.ReviewCommand cmd,String digest) {
    if (cmd instanceof RowCsvChoices.Command) {
      var answer=replayAnswer(h,cmd.key(),digest);
      if (answer!=null) return answer;
      var past=db.sql("""
          select practice_id,revision,request_hash from ouf_onboarding.csv_row_choice
            where tenant_id=:t and issuer=:i and subject_id=:s and command_key=:k
          """).param("t",h.tenant()).param("i",h.issuer()).param("s",h.subject()).param("k",cmd.key()).query().listOfRows();
      if (past.isEmpty()) return null;
      RowCsvAccess.sameIntent(digest,(String)past.getFirst().get("request_hash"));
      int opened=(int)past.getFirst().get("revision");
      if (opened>h.revision()) return null; // Recorded after this reading: the lock shows it.
      if (opened<h.revision()) throw stale();
      return accessResponse(h);
    }
    boolean meaning=cmd instanceof RowCsvMeanings.Command;
    var table=meaning?"csv_meaning_command":"csv_access_command";
    var columns=meaning?"revision,request_hash,outcome,version":"revision,request_hash";
    var past=db.sql("select "+columns+" from ouf_onboarding."+table+
        " where tenant_id=:t and issuer=:i and subject_id=:s and command_key=:k")
        .param("t",h.tenant()).param("i",h.issuer()).param("s",h.subject()).param("k",cmd.key()).query().listOfRows();
    if (past.isEmpty()) return null;
    var row=past.getFirst();
    RowCsvAccess.sameIntent(digest,(String)row.get("request_hash"));
    if (meaning && (int)row.get("version")>h.version()) return null;
    if ("SAVED".equals(row.get("outcome"))) {
      var draft=(RowCsvMeanings.Command)cmd;
      var original=db.sql("""
          select r.meaning_basis,r.meaning_offers,r.personal_warnings,c.model from ouf_onboarding.csv_revision r
            join ouf_onboarding.csv_receipt c using(practice_id,revision) where r.practice_id=:p and r.revision=:r
          """)
          .param("p",h.id()).param("r",row.get("revision")).query().singleRow();
      return CsvMeaningHistory.saved((Integer)row.get("version"),document((String)original.get("meaning_basis")),
          document((String)original.get("meaning_offers")),
          draft.columns(),personal(h.id(),document((String)original.get("personal_warnings")),document((String)original.get("model"))));
    }
    if (!Objects.equals(row.get("revision"),h.revision())
        && !(meaning && h.meaning()!=null && (int)row.get("revision")>=h.meaning().origin())) throw stale();
    return accessResponse(h);
  }

  private Map<String,Object> selection(PrincipalContext actor,UUID challenge,Head before,RowCsvAccess.ReviewCommand cmd,
      String digest,java.util.function.Function<Head,Map<String,Object>> commit) {
    UUID id=before.id();
    return tx.execute(status->{
      // Separate statement: a concurrent waiter must observe the winner's new transition.
      db.sql("select lock_version from ouf_onboarding.onboarding_version where onboarding_version_id=:p for update")
          .param("p",id).query(Integer.class).single();
      var h=head(actor.tenantId(),id,true);
      h.owner(actor);
      authorize(actor,RowModelService.REVIEW,h.sourceId(),"COMMAND");
      mandate(h,h.batch());
      if(termPublication(h)) throw refreshing();
      var prior=replaySelection(h,cmd,digest);
      if (prior!=null) return prior;
      if (before.version()!=h.version() || h.phase()!=Phase.IN_REVIEW || !challenge.equals(h.challenge())
          || h.expired() || !"CREATED".equals(h.challengeStatus())
          || !RowDraft.basis(h.model()).equals(h.basis())) throw stale();
      RowCsvAccess.current(cmd,h.version(),configuration(h));
      if (!db.sql("""
          select exists(select from ouf_onboarding.approval_challenge where challenge_id=:c
            and onboarding_version_id=:p and config_revision=:v and configuration_hash=:h
            and status='CREATED' and expires_at>clock_timestamp() for update)
          """).param("c",challenge).param("p",id).param("v",h.version()).param("h",cmd.configurationHash())
          .query(Boolean.class).single()) throw stale();
      return commit.apply(h);
    });
  }

  private void invalidateSelection(Head h,RowCsvAccess.ReviewCommand cmd,long epoch) {
    invalidateSelection(h,cmd.configurationHash(),epoch);
  }

  private void invalidateSelection(Head h,String configurationHash,long epoch) {
    if (catalogEpoch(h.tenant(),true)!=epoch) throw stale();
    if (db.sql("""
        update ouf_onboarding.approval_challenge set status='INVALIDATED'
          where challenge_id=:c and onboarding_version_id=:p and config_revision=:v and configuration_hash=:h
            and status='CREATED' and expires_at>clock_timestamp()
        """).param("c",h.challenge()).param("p",h.id()).param("v",h.version()).param("h",configurationHash).update()!=1)
      throw stale();
  }

  private Map<String,Object> queueSelection(Head h,boolean repin) {
    var id=h.id();
    int revision=h.revision()+1;
    advance(id,h,Phase.VERIFYING,null,repin);
    if (CodelistProfiles.third(h.selection())) recovery.queueThird(h.tenant(),id,revision);
    else recovery.queueAssessment(h.tenant(),id,revision);
    return accessResponse(head(h.tenant(),id,false));
  }

  Map<String,Object> meanings(PrincipalContext actor,UUID challenge,UUID id,RowCsvMeanings.Command cmd) {
    var before=reviewOwner(actor,id);
    if (before.meaning()==null) throw meaningRequired();
    var digest=hash(JSON.valueToTree(List.of(id,challenge,cmd)));
    var replay=replaySelection(before,cmd,digest);
    if (replay!=null) return replay;
    if (renewable(before)) throw replaced(replaceExpired(before));
    long epoch=catalogEpoch(before.tenant(),false);
    var plan=before.meaning();
    var warnings=JSON.createObjectNode();
    ObjectNode next=null;
    String evidence=null;
    // Do not touch storage for drafts, confirmations or polls. A changed inclusion set has its own file digest.
    if (cmd.complete() && challenge.equals(before.challenge()) && before.phase()==Phase.IN_REVIEW
        && before.version()==cmd.expectedVersion()) {
      RowCsvAccess.current(cmd,before.version(),configuration(before));
      if (CsvVersions.replaces(before.opening())) live(before);
      var composed=RowCsvMeanings.compose(plan.basis(),plan.offers(),cmd.columns(),personal(before));
      if (!composed.equals(plan.basis())) {
        next=composed.deepCopy();
        next.set("source",before.source());
        RowCsvReaderBinding.complete(next,before.proofs());
        RowCsvAccess.useCatalog(next,before.pin().get("catalog"));
        try {
          RowCsvNumbers.check(next);
          if (CodelistCsvV2.proposals(next).isEmpty()) {
            RowDraft.human(before.analysis(),before.pin(),before.source(),next,before.basis(),localKeyEnabled());
            RowCodelist.requireClassification(next,before.pin());
          }
          new RowCsvTerms(next,before.pin(),localKeyEnabled());
          if (before.proofs()!=null) RowDraft.readers(next,before.proofs());
        } catch (IllegalArgumentException invalid) {
          throw RowCsvMeanings.rejected(plan.basis(),composed,invalid.getMessage());
        }
        evidence=hash(RowCsv.freeze(next,storage.getObject().get(before.staging()),before.choices(),warnings,
            before.proofs()!=null,before.proofs()==null?null:before.proofs().rule()).columns());
      }
    }
    var revision=next;
    var fileHash=evidence;
    return selection(actor,challenge,before,cmd,digest,h->{
      var outcome=snapshot(h).state().select(cmd.complete(),revision!=null);
      if (outcome==CsvMeaningHistory.Outcome.CONFIRMED && CsvVersions.replaces(h.opening())
          && alreadyCurrent(h,plan.basis(),cmd.columns())) {
        invalidateSelection(h,cmd,epoch);
        meanings.append(id,challenge,h.revision(),h.version()+1,cmd,digest,CsvMeaningHistory.Outcome.CONFIRMED);
        advance(h,Phase.CURRENT);
        return accessResponse(head(h.tenant(),id,false));
      }
      if (outcome==CsvMeaningHistory.Outcome.VERIFYING) {
        invalidateSelection(h,cmd,epoch);
        var wire=revision.deepCopy();
        RowCsvAccess.useCatalog(wire,plan.basis().get("catalog"));
        wire.set("source",plan.basis().get("source"));
        RowCsvReaderBinding.references(wire);
        var saved=h.selection()==null?null:CodelistCsvV2.proposals(revision);
        saveRevision(h,cmd.key(),digest,revision,fileHash,warnings,h.pinVersion(),h.readerRevision(),hash(wire),saved,
            plan.revision(wire));
      } else {
        if (catalogEpoch(h.tenant(),true)!=epoch || db.sql("""
            update ouf_onboarding.approval_challenge set config_revision=config_revision+1
              where challenge_id=:c and config_revision=:v and status='CREATED' and expires_at>clock_timestamp()
            """).param("c",challenge).param("v",h.version()).update()!=1) throw stale();
      }
      meanings.append(id,challenge,h.revision(),h.version()+1,cmd,digest,outcome);
      if (outcome==CsvMeaningHistory.Outcome.VERIFYING) return queueSelection(h,false);
      advance(h,Phase.IN_REVIEW);
      if (outcome==CsvMeaningHistory.Outcome.SAVED)
        return CsvMeaningHistory.saved(h.version()+1,plan.basis(),plan.offers(),cmd.columns(),personal(h));
      return accessResponse(head(h.tenant(),id,false));
    });
  }

  Map<String,Object> access(PrincipalContext actor,UUID challenge,UUID id,RowCsvAccess.Command cmd) {
    var before=reviewOwner(actor,id);
    if (before.meaning()!=null) throw meaningRequired();
    // Polling an accepted command must not multiply calls to a paused dependency.
    long epoch=catalogEpoch(before.tenant(),false);
    var release=challenge.equals(before.challenge()) && before.phase()==Phase.IN_REVIEW
        ?catalog(before):null;
    boolean repin=release!=null && !release.matches(before.pin());
    if (repin && before.selection()!=null && CodelistPractice.present(before.model())) {
      RowCsvAccess.current(cmd,before.version(),configuration(before));
      // Semantic rereads the committed pin. Retire this challenge before asking for a revision on the new release.
      blockReviewTerms(actor,before,Map.of(),release,epoch);
      throw staleCard();
    }
    if (repin && !reviewBindingsMatch(before,release)) throw stale();
    String digest=hash(JSON.valueToTree(List.of(id,challenge,cmd)));
    var saved=before.selection()==null?null:savedProposals(before);
    var refreshed=JSON.createArrayNode();
    var checked=before.basis()==null?null:before.basis().deepCopy();
    if (release!=null && CodelistPractice.present(checked)) {
      RowCsvAccess.current(cmd,before.version(),configuration(before));
      var revised=RowCsvAccess.revise(checked,cmd,personal(before));
      if (!revised.equals(checked)) {
        CodelistPractice.reset(revised,saved);
        var frozen=RowCsv.freeze(revised,storage.getObject().get(before.staging()),before.choices());
        require(hash(frozen.columns()).equals(before.digest()),"VALUE_EVIDENCE_MISSING");
        var entering=RowCsvRows.entering(revised.get("plan"),frozen.columns(),frozen.asset().get("rowGroups"));
        refreshed.addAll(CodelistPractice.verifyCsv(revised,before.pin(),entering,semantic,()->{
              authorize(actor,RowModelService.REVIEW,before.sourceId(),"COMMAND");
              mandate(before,before.batch());
            },before.readers()));
        checked.set("plan",revised.required("plan"));
      }
    }
    return selection(actor,challenge,before,cmd,digest,h->{
      var next=RowCsvAccess.revise(h.basis(),cmd,personal(h));
      int revision=next.required("revision").intValue();
      boolean changed=revision!=h.revision();
      if (changed && CodelistPractice.present(next)) {
        require(!refreshed.isEmpty() && !repin,"CODELIST_REVERIFY_REQUIRED");
        CodelistPractice.copyVerification(next,checked);
      }
      var origin=accessRevision(h.id(),h.revision(),false).orElseGet(()->JSON.createObjectNode()
          .put("originRevision",h.revision()).put("originBasisHash",hash(h.basis())));
      if (changed) {
        invalidateSelection(h,cmd,epoch);
        int pinVersion=h.pinVersion();
        if (repin) {
          savePin(id,h.pin().deepCopy().put("version",++pinVersion),release);
          RowCsvAccess.useCatalog(next,release.catalog());
        }
        saveRevision(h,cmd.key(),digest,next,h.digest(),h.warnings(),pinVersion,h.readerRevision(),
            accessProposalHash(id,origin,cmd,next),saved,null);
        if (!refreshed.isEmpty()) CodelistReview.saveCsv(db,next,refreshed,h.version()+1,h.pin());
      }
      if (db.sql("""
          insert into ouf_onboarding.csv_access_command(tenant_id,issuer,subject_id,command_key,request_hash,
            practice_id,challenge_id,from_revision,revision,origin_revision,origin_basis_hash,open_ordinals,checked_ordinals)
          values(:t,:i,:s,:k,:hash,:p,:c,:fromRev,:r,:origin,:basis,cast(:open as jsonb),cast(:checked as jsonb))
          on conflict do nothing
          """).param("t",h.tenant()).param("i",h.issuer()).param("s",h.subject()).param("k",cmd.key()).param("hash",digest)
          .param("p",id).param("c",challenge).param("fromRev",h.revision()).param("r",revision)
          .param("origin",origin.required("originRevision").intValue()).param("basis",origin.required("originBasisHash").asText())
          .param("open",canonical(JSON.valueToTree(cmd.open()))).param("checked",canonical(JSON.valueToTree(cmd.checked())))
          .update()!=1) throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
      if (!changed) return accessResponse(h);
      return queueSelection(h,repin);
    });
  }

  private static final String ALREADY_CURRENT="L’elenco è già aggiornato.";

  private Map<String,Object> accessResponse(Head h) {
    if (h.phase()==Phase.CURRENT)
      return Map.of("state","CURRENT","version",h.version(),"message",ALREADY_CURRENT);
    if (h.phase()==Phase.VERIFYING)
      return Map.of("state","VERIFYING","revision",h.revision(),"version",h.version());
    if (h.phase()!=Phase.IN_REVIEW || h.expired() || !"CREATED".equals(h.challengeStatus())) throw stale();
    return Map.of("state","IN_REVIEW","revision",h.revision(),"version",h.version(),
        "challengeId",h.challenge(),"configurationHash",configuration(h));
  }

  Optional<UUID> challenge(String tenant,UUID challenge) {
    return db.sql("select practice_id from ouf_onboarding.csv_review where tenant_id=:t and challenge_id=:c")
        .param("t",tenant).param("c",challenge).query(UUID.class).optional();
  }

  /** Same owner, file custody and active source permission as the rows page. */
  void requireReminderAccess(PrincipalContext actor,UUID id,String source) {
    if (!mcp.isBlank() && mcp.equals(actor.servicePrincipalId())) throw new SecurityException();
    if (!reviewer(actor,id).sourceId().equals(source)) throw new SecurityException();
  }

  void referenceAuthority(PrincipalContext actor,String source) {
    referenceAccess(actor,source);
    authorize(actor,RowModelService.REVIEW,source,"COMMAND");
  }

  private void referenceAccess(PrincipalContext actor,String source) {
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || actor.servicePrincipalId()!=null) throw new SecurityException();
    authorize(actor,READ,source,"READ");
    authorize(actor,PREPARE,source,"COMMAND");
  }

  ReferenceReview.Card referenceCard(PrincipalContext actor,UUID id,boolean lock) {
    var h=ownedReview(actor,id,lock);
    referenceAccess(actor,h.sourceId());
    if(h.withdrawn() || h.challenge()==null || h.model()==null) throw staleCard();
    boolean published=h.phase()==Phase.APPROVED && "CONFIRMED".equals(h.challengeStatus())
        && CsvVersionDestinations.publishedReference(db,actor,id);
    if(!published && (h.phase()!=Phase.IN_REVIEW || h.expired() || !"CREATED".equals(h.challengeStatus()))) throw staleCard();
    if(db.sql("select exists(select from ouf_authorization.row_iam_revocation where tenant_id=? and source_id=? and closes)")
        .param(h.tenant()).param(h.sourceId()).query(Boolean.class).single()) throw new SecurityException();
    mandate(h,h.batch());
    if(!published && CsvVersions.replaces(h.opening())) versions.current(owner(h),h.opening());
    return new ReferenceReview.Card(id,h.tenant(),h.sourceId(),h.version(),h.revision(),configuration(h),
        published?Instant.now().plusSeconds(900):h.expiresAt(),
        h.model(),h.opening(),binding->readFile(h,bytes->ReferenceReview.samples(h.model(),bytes,h.choices(),h.rowsHash(),binding)));
  }

  private Head reviewer(PrincipalContext actor,UUID id) {
    var h=ownedReview(actor,id,false);
    authorize(actor,RowModelService.REVIEW,h.sourceId(),"COMMAND");
    return h;
  }

  private Head ownedReview(PrincipalContext actor,UUID id,boolean lock) {
    if (actor.actorType()!=PrincipalContext.ActorType.HUMAN) throw new SecurityException();
    db.sql("select asset_id from ouf_onboarding.csv_practice where practice_id=:p and tenant_id=:t and issuer=:i and subject_id=:s")
        .param("p",id).param("t",actor.tenantId()).param("i",actor.issuer()).param("s",actor.subjectId())
        .query(UUID.class).optional().ifPresent(asset->UploadedFileExpiry.requireAvailable(db,asset));
    var h=head(actor.tenantId(),id,lock);
    h.owner(actor);
    return h;
  }

  private Head versionOwner(PrincipalContext actor,UUID id,boolean locked) {
    if(versions==null || actor.servicePrincipalId()!=null || actor.actorType()!=PrincipalContext.ActorType.HUMAN)
      throw new SecurityException();
    if(!locked && db.sql("""
        select exists(select from ouf_onboarding.csv_practice p join ouf_onboarding.source s using(source_id)
          join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id
          where p.practice_id=:p and p.tenant_id=:t and p.issuer=:i and p.subject_id=:u
            and (v.state='REVOKED' or s.status='DISABLED'))
        """).param("p",id).param("t",actor.tenantId()).param("i",actor.issuer()).param("u",actor.subjectId())
        .query(Boolean.class).single()) throw new IllegalArgumentException("CSV_WITHDRAWN");
    var h=locked?head(actor.tenantId(),id,true):reviewer(actor,id);
    h.owner(actor);
    if(h.opening()==null) throw new SecurityException();
    authorize(actor,RowModelService.REVIEW,h.sourceId(),"COMMAND");
    authorize(actor,READ,h.sourceId(),"READ");
    authorize(actor,PREPARE,h.sourceId(),"COMMAND");
    mandate(h,h.batch());
    versions.current(owner(h),h.opening());
    return h;
  }

  private static void currentRevision(Head h,int revision) {
    require(h.revision()==revision && h.phase().awaitsPerson() && h.model()!=null
        && h.model().path("revision").asInt()==revision,"THS_REVIEW_STALE_CARD");
  }

  /** The pre-challenge view is private. Resolve ordinals from the same two immutable models at confirmation. */
  public ObjectNode renameView(PrincipalContext actor,UUID id,int revision) {
    var h=versionOwner(actor,id,false);
    currentRevision(h,revision);
    require(CsvVersions.replaces(h.opening()),"CSV_RENAME");
    var base=versions.base(owner(h),h.opening().get("destination"));
    var view=JSON.createObjectNode().put("configurationHash",configuration(h));
    view.set("previous",base.model().requiredAt("/source/projection/header"));
    view.set("current",h.model().requiredAt("/source/projection/header"));
    return view;
  }

  private ObjectNode rename(PrincipalContext actor,UUID id,ObjectNode b) {
    var key=CsvHuman.id(b.get("commandKey").textValue());
    var digest=hash(b);
    long epoch=catalogEpoch(actor.tenantId(),false);
    return tx.execute(status->{
      var h=versionOwner(actor,id,true);
      var replay=db.sql("""
          select request_hash,decision_ref,revision from ouf_onboarding.csv_rename_decision
          where practice_id=:p and command_key=:key
          """).param("p",id).param("key",key).query((r,i)->{
            require(digest.equals(r.getString(1)),"IDEMPOTENCY_CONFLICT");
            return JSON.createObjectNode().put("decisionRef",r.getString(2)).put("revision",r.getInt(3));
          }).optional();
      if(replay.isPresent()) return replay.get();
      currentRevision(h,b.get("revision").intValue());
      require(CsvVersions.replaces(h.opening()) && h.revision()<Integer.MAX_VALUE,"CSV_RENAME");
      require(configuration(h).equals(b.get("configurationHash").textValue()),"THS_REVIEW_STALE_CARD");
      var destination=h.opening().get("destination");
      var base=versions.base(owner(h),destination);
      var decision=UUID.randomUUID();
      var changes=CsvVersionAuthority.changes(base.model(),h.model(),b.get("pairs"),decision);
      var saved=savedProposals(h);
      var renamed=RowDraft.successor(h.model());
      // The worker verifies the lists of a chosen meaning again, and accepts only their proposals.
      var next=h.meaning()==null?renamed:CodelistPractice.unverified(renamed,saved);
      var proof=b.deepCopy().put("baseHash",hash(base.model())).put("modelHash",hash(h.model()))
          .put("nextHash",hash(CodelistPractice.unverified(renamed,saved)));
      proof.set("destination",destination);
      proof.set("changes",changes);
      if(h.phase()==Phase.IN_REVIEW) invalidateSelection(h,configuration(h),epoch);
      saveRevision(h,key,digest,next,h.digest(),h.warnings(),h.pinVersion(),h.readerRevision(),hash(next),
          saved,h.meaning()==null?null:h.meaning().revision(RowDraft.successor(h.meaning().basis())));
      db.sql("""
          insert into ouf_onboarding.csv_rename_decision(practice_id,revision,tenant_id,issuer,subject_id,
              decision_ref,command_key,request_hash,evidence) values(:p,:r,:t,:i,:s,:d,:k,:hash,:evidence)
          """).param("p",id).param("r",h.revision()+1).param("t",h.tenant()).param("i",h.issuer()).param("s",h.subject())
          .param("d",decision).param("k",key).param("hash",digest).param("evidence",canonical(proof)).update();
      versions.comparisons.checkRename(new CsvComparisons.Key(id,h.revision()+1),base,next,changes);
      queueSelection(h,false);
      return JSON.createObjectNode().put("decisionRef",decision.toString()).put("revision",h.revision()+1);
    });
  }

  public ObjectNode csvVersion(CsvHuman.Reviewer human,UUID id,String op,byte[] raw) {
    human.active();
    var actor=human.actor();
    var b=CsvHuman.selector(op,raw);
    var h=versionOwner(actor,id,false);
    if("rename".equals(op)) return rename(actor,id,b);
    int revision=b.get("revision").intValue();
    currentRevision(h,revision);
    var key=new CsvComparisons.Key(id,revision);
    var journal=versions.comparisons;
    require(journal.reserved(key),"CSV_INCOMPLETE");
    if("renew".equals(op)) return tx.execute(status->{
      currentRevision(versionOwner(actor,id,true),revision);
      human.active();
      return journal.renew(key,actor,new CsvComparisons.Renewal(b.get("version").longValue(),b.get("decisionRef").asText(),
          b.get("reason").asText(),b.get("attempts").intValue(),b.get("seconds").intValue()));
    });
    if("lookup".equals(op)) {
      var state=journal.status(key);
      var out=JSON.createObjectNode().put("practiceRef",id.toString()).put("revision",revision);
      for(String field:List.of("version","state","comparisonRef","expiresAt","renewable","retryAt","code"))
        out.set(field,state.get(field));
      out.set("comparisonHash",state.path("result").get("comparisonHash"));
      if("SERVICE_UNAVAILABLE".equals(out.path("code").asText())) out.put("code","CSV_SERVICE_WAIT");
      return out;
    }
    var page=journal.differences(key,b.get("comparisonHash").asText(),b.get("offset").intValue(),b.get("limit").intValue(),human);
    currentRevision(versionOwner(actor,id,false),revision);
    human.active();
    return page.map(value->CsvHuman.page(revision,value)).orElse(null);
  }

  private Head reviewing(PrincipalContext actor,UUID challenge,UUID id) {
    var h=reviewer(actor,id);
    if (!challenge.equals(h.challenge())) {
      if (challenge(h.tenant(),challenge).filter(id::equals).isEmpty()) throw staleCard();
      h=followComparison(h);
      if (h.phase()==Phase.VERIFYING && h.meaning()==null) throw refreshing();
      if (h.phase().decided() && !"INVALIDATED".equals(h.challengeStatus())) throw replaced(h);
      if (h.meaning()==null && h.phase()==Phase.IN_REVIEW && db.sql("""
          select exists(select from ouf_onboarding.csv_access_command
            where practice_id=:p and challenge_id=:c and revision=:r)
          """).param("p",id).param("c",challenge).param("r",h.revision()).query(Boolean.class).single()) {
        mandate(h,h.batch());
        throw replaced(h);
      }
      if (h.phase().decided() || h.meaning()==null) throw closed(h,challenge);
      mandate(h,h.batch());
      throw replaced(replaceExpired(h));
    }
    return h;
  }

  private boolean termPublication(Head h) {
    // An expired or replaced CSV challenge must not be held open by an older plan.
    if(h.phase()==Phase.IN_REVIEW && h.expired()) return false;
    return h.meaning()!=null && db.sql("""
        select exists(select from ouf_onboarding.csv_term_plan
          where practice_id=:p and challenge_id=:c and state in ('PUBLISHING','REFRESHING')
            and (reason is null or reason in ('WAITING','LOGIN_REQUIRED')))
        """).param("p",h.id()).param("c",h.challenge()).query(Boolean.class).single();
  }

  Map<String,Object> card(PrincipalContext actor,UUID challenge,UUID id) {
    var h=reviewing(actor,challenge,id);
    if (h.phase()==Phase.VERIFYING || termPublication(h)) throw refreshing();
    if (renewable(h)) throw replaced(replaceExpired(h));
    if (h.phase()==Phase.STALE || "INVALIDATED".equals(h.challengeStatus()))
      throw h.meaning()==null || h.refusal()==null ? closed(h,challenge) : staleCard(h);
    long epoch=catalogEpoch(h.tenant(),false);
    if (h.phase()==Phase.IN_REVIEW) {
      mandate(h,h.batch());
      RowSemantic.Release release;
      boolean matches;
      try {
        release=catalog(h);
        matches=release.matches(h.pin()) || reviewBindingsMatch(h,release);
      } catch (RuntimeException failure) {
        if (dependencyDelay(failure)!=null) setReviewTermWait(actor,challenge,id,h.version(),Map.of());
        throw failure;
      }
      if (!matches) {
        if (h.meaning()!=null) throw refreshing();
        blockReviewTerms(actor,h,Map.of(),release,epoch);
        throw staleCard();
      }
    }
    var result=tx.execute(status->{
      var current=head(h.tenant(),id,true);
      if (current.phase()==Phase.VERIFYING) throw refreshing();
      if (current.version()!=h.version() || catalogEpoch(h.tenant(),true)!=epoch) throw staleCard();
      authorize(actor,RowModelService.REVIEW,current.sourceId(),"COMMAND");
      var card=new LinkedHashMap<>(db.sql("""
          select challenge_id,source_id,onboarding_version_id,configuration_hash,expires_at,status
          from ouf_onboarding.approval_challenge where challenge_id=:c and configuration_hash=:h
          """).param("c",challenge).param("h",configuration(h)).query().singleRow());
      card.put("lockVersion",h.version());
      card.put("csvPractice",true);
      var codelists=codelists(h);
      rowTotals(h).ifPresent(totals->card.put("rowCounts",totals.page()));
      if (h.meaning()!=null) {
        var selection=snapshot(h);
        card.put("meaningReview",RowCsvMeanings.review(h.basis(),h.meaning().offers(),selection.choices(),
            selection.settled(),personal(h),meanings.marks(h.id(),h.revision()),h.meaning().basis(),codelists));
        card.put("vocabularyRevisions",h.meaning().vocabularies());
      }
      if (h.warnings()!=null) {
        card.put("columnAccess",columnAccess);
        links(h).filter(choices->!h.phase().decided()
            || approvedLinks(h)==!RowCsvLinks.shown(h.model(),choices).isEmpty()).ifPresent(choices->{
          card.put("linksChoice",choices);
          if (h.meaning()!=null) RowCsvMeanings.places((ObjectNode)card.get("meaningReview"),h.meaning().offers());
        });
        if (localKeyEnabled() && h.eligible()) card.put("localKeyEnabled",true);
        card.put("personalWarnings",personal(h));
      }
      card.put("configuration",h.terms());
      var version=version(h.id(),h.model(),h.opening());
      if (version!=null) card.put("listVersion",version.card());
      var progress=progress(h);
      rowTotals(h).ifPresent(totals->{
        progress.put("heldRows",totals.held());
        progress.put("rowCount",totals.rows());
        progress.put(RowCsvRowOutcome.FIELD,totals.told(h.phase()==Phase.IN_REVIEW));
      });
      refusedRows(h).map(Refused::outcome).ifPresent(told->progress.put(RowCsvRowOutcome.FIELD,told));
      card.put("onboardingState",progress.get("state"));
      card.put("progress",progress);
      if ("IN_REVIEW".equals(progress.get("state")))
        excess(h).ifPresent(excess->card.put("capacity",excess.card(h.model())));
      if (h.phase().decided()) decision(h).ifPresent(value->card.put("decision",value));
      if (publishedData && visible(h)!=null) card.put("publishedDataUrl",publishedDataUrl(h));
      card.put("rowModel",h.model());
      if (h.proofs()!=null) card.put("readerProofs",h.proofs().transport());
      var fileName=Objects.toString(files.asset(h.asset()).get("display_name"),"File CSV");
      ManagedFileService.validateFileName(fileName);
      card.put("reviewSnapshot",Map.of("file",Map.of("fileName",fileName,"assetId",h.asset()),"owner",h.subject(),"sourceName",h.sourceId()));
      files.expiry(List.of(h.asset())).values().forEach(expiry->card.put("fileExpiry",expiry));
      card.put("vocabularyUnverified",h.pin().path("classifications").isEmpty());
      card.put("codelists",codelists);
      if (h.revision()>1) {
        var before=db.sql("""
            select coalesce(mv.basis,r.basis) basis,w.challenge_id from ouf_onboarding.csv_revision r
            left join ouf_onboarding.csv_meaning_verification mv using(practice_id,revision)
            left join ouf_onboarding.csv_review w using(practice_id,revision)
            where r.practice_id=:p and r.revision<:r
              and (r.revision=1 or not exists(select from ouf_onboarding.csv_meaning_refusal x
                where (x.practice_id,x.revision)=(r.practice_id,r.revision)))
            order by r.revision desc,w.review_version desc limit 1
            """).param("p",h.id()).param("r",h.revision()).query().singleRow();
        card.put("previousPlan",document((String)before.get("basis")).get("plan"));
        if (before.get("challenge_id") instanceof UUID previous) card.put("previousFeedback",feedback(previous));
      }
      return card;
    });
    // Keep an optional read failure outside the transaction that builds the ordinary card.
    if (h.phase()==Phase.IN_REVIEW && h.meaning()!=null && CsvVersions.replaces(h.opening()))
      publishedChoices(h,(ObjectNode)result.get("meaningReview"));
    return result;
  }

  // The last selection covered by this approval, even after expiry of the old upload.
  private Optional<Map.Entry<JsonNode,CsvMeaningHistory.Plan>> publishedSelection(Head h,CsvIdentityPlan.Base base) {
    var previous=UUID.fromString(base.start().required("practiceRef").asText());
    return db.sql("""
        select m.choices,r.meaning_offers,r.meaning_basis,r.meaning_origin,r.meaning_references
        from ouf_onboarding.approval_decision d
        join ouf_onboarding.csv_meaning_command m on m.practice_id=d.onboarding_version_id
          and m.version<=d.config_revision
        join ouf_onboarding.csv_revision r on r.practice_id=m.practice_id and r.revision=m.revision
        where d.decision_id=:d and d.decision='APPROVE' and m.practice_id=:p and m.tenant_id=:t
        order by m.version desc limit 1
        """).param("d",UUID.fromString(base.decisionId())).param("p",previous).param("t",h.tenant())
        .query((r,i)->Map.entry(document(r.getString(1)).required("columns"),new CsvMeaningHistory.Plan(
            document(r.getString(2)),document(r.getString(3)),r.getInt(4),document(r.getString(5))))).optional();
  }

  private Optional<List<Integer>> publishedOpen(Head h,CsvIdentityPlan.Base base,JsonNode choices) {
    var previous=UUID.fromString(base.start().required("practiceRef").asText());
    var visibility=new VisibilityStore(db).published(h.tenant(),h.sourceId(),previous);
    if (visibility.isPresent()) {
      var m=visibility.get();
      if (m.busy() || m.log.has("hidden") || m.log.has("confirm") || m.log.has("restoreLimit")
          || m.current().path("withdrawn").asBoolean(true)) return Optional.empty();
      return VisibilityPlan.publicOrdinals(base.model(),VisibilityWire.iris(m.current().at("/open/columns")));
    }
    if (visibilityEnabled) return Optional.empty();
    var visible=new ArrayList<Integer>();
    for (var c:choices) if (c.path("open").asBoolean()) visible.add(c.get("ordinal").intValue());
    return Optional.of(visible);
  }

  private boolean alreadyCurrent(Head h,ObjectNode proposed,JsonNode columns) {
    if (h.termWait()!=null || h.pendingMeaning() || h.receipt()==null || !"PASS".equals(h.model().at("/result/status").asText())) return false;
    var base=versions.latest(owner(h),h.sourceId()).orElse(null);
    if (base==null || !h.source().requiredAt("/observed/fileHash").equals(base.start().get("fileHash"))
        || !hash(h.choices().json()).equals(base.start().path("choicesHash").asText())) return false;
    var selection=publishedSelection(h,base);
    if (selection.isEmpty()) return false;
    var prior=selection.get();
    // Both sides use the person's choice of vocabulary, before verification adds its receipts.
    new VisibilityStore(db).read(h.tenant(),h.sourceId(),true);
    return publishedOpen(h,base,prior.getKey()).filter(open->RowCsvMeanings.sameSelection(
        prior.getValue(),prior.getKey(),open,h.meaning().revision(proposed),columns)).isPresent();
  }

  private void publishedChoices(Head h,ObjectNode review) {
    try {
      var destination=h.opening().required("destination");
      var base=versions.base(owner(h),destination);
      if (h.source().at("/observed/fileHash").equals(base.start().get("fileHash"))) review.put("sameFile",true);
      var selection=publishedSelection(h,base);
      if (selection.isEmpty()) {
        review.put("baseUnavailable",true);
        return;
      }
      var choices=selection.get().getKey();
      var visible=publishedOpen(h,base,choices);
      if (visible.isEmpty()) {
        review.put("baseUnavailable",true);
        return;
      }
      RowCsvMeanings.published(review,h.meaning(),base.model(),selection.get().getValue(),choices,visible.get());
    } catch (RuntimeException failure) {
      // Only a help: whatever happens here, the person can still choose every column.
      LOG.warn("CSV_PUBLISHED_CHOICES_UNAVAILABLE cause={}",
          failure.getClass().getSimpleName());
      review.put("baseUnavailable",true);
    }
  }

  /** One file at a time: the scan holds the whole file in memory. Who does not find room asks again. */
  private final java.util.concurrent.Semaphore valueReadings=new java.util.concurrent.Semaphore(1);

  /** Recomputed on every step, before dispatch and under the practice fence at commit. */
  record TermContext(UUID practice,UUID challenge,int version,int revision,String domain,String basis,
                     String binding,JsonNode columns,boolean editable) {}

  TermContext termContext(PrincipalContext actor,UUID challenge,boolean lock) {
    if (!mcp.isBlank() && mcp.equals(actor.servicePrincipalId())) throw new SecurityException();
    var id=challenge(actor.tenantId(),challenge).orElseThrow(SecurityException::new);
    if(lock) db.sql("select lock_version from ouf_onboarding.onboarding_version where onboarding_version_id=:p for update")
        .param("p",id).query(Integer.class).single();
    var h=reviewer(actor,id);
    return termContext(h,challenge);
  }

  private TermContext termContext(Head h,UUID challenge) {
    var id=h.id();
    mandate(h,h.batch());
    require(!h.withdrawn() && h.meaning()!=null && h.eligible(),RowCsvTermPlan.CONTEXT);
    boolean editable=h.phase()==Phase.IN_REVIEW && challenge.equals(h.challenge()) && !h.expired()
        && "CREATED".equals(h.challengeStatus()) && h.termWait()==null;
    var binding=JSON.createArrayNode().add(h.tenant()).add(h.issuer()).add(h.subject()).add(id.toString())
        .add(h.asset().toString()).add(hash(h.source())).add(h.meaning().offers().required("rowClassRef"))
        .add(hash(h.pin())).add(editable?configuration(h):"");
    return new TermContext(id,challenge,h.version(),h.revision(),h.meaning().offers().get("rowClassRef").asText(),
        hash(h.meaning().basis()).substring(7),hash(binding),h.meaning().offers().get("columns"),editable);
  }

  boolean adoptionPermission(PrincipalContext actor,String analysis) {
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || actor.servicePrincipalId()!=null
        || !actor.scopes().contains("ouf.semantic.discovery") || analysis==null || !analysis.matches("[a-f0-9]{64}"))
      return false;
    var resource=new ResourceContext("semantic.proposalcommand",analysis,actor.tenantId(),null,Map.of("module","SEMANTIC"));
    return grants.authorizeActive(actor,resource,"ouf.semantic.discovery.adopt","COMMAND",Instant.now()).allowed();
  }

  boolean termPermission(PrincipalContext actor,String capability,String operation) {
    try { authorize(actor,"ouf.semantic."+capability,null,operation); return true; }
    catch(SecurityException denied) { return false; }
  }

  // Read the new release and verify every reference outside the transaction that changes the CSV.
  Runnable requestTargets(PrincipalContext actor,TermContext context,ObjectNode targets) {
    var h=valuesOwner(actor,context.challenge(),context.practice());
    return requestTargets(h,context,targets);
  }

  private Runnable requestTargets(Head h,TermContext context,ObjectNode targets) {
    var epoch=catalogEpoch(h.tenant(),false);
    var release=steady(()->catalog(h),found->pinTargets(targets,context.domain(),h.meaning().references(),found,
        query->semantic.terms(h.tenant(),query)));
    return ()->{
      var current=lock(h);
      require(current.version()==context.version() && current.phase()==Phase.IN_REVIEW
          && current.challenge().equals(context.challenge()),RowCsvTermPlan.CONTEXT);
      // The notice of the release just rebuilt is not a change of the practice. Read again.
      if(catalogEpoch(h.tenant(),true)!=epoch) throw new RowDelivery.Transient(0);
      if(db.sql("""
          update ouf_onboarding.approval_challenge set status='INVALIDATED'
          where challenge_id=:c and onboarding_version_id=:p and config_revision=:v
            and status='CREATED' and expires_at>clock_timestamp()
          """).param("c",h.challenge()).param("p",h.id()).param("v",h.version()).update()!=1) throw stale();
      boolean repin=!release.matches(current.pin());
      if(repin) savePin(h.id(),h.pin().deepCopy().put("version",h.pinVersion()+1),release);
      advance(h.id(),current,Phase.CHANGES_REQUESTED,null,repin);
    };
  }

  // Only release lookup and the local handoff are covered by the table mandate.
  // The published revisions have already been read and verified through HUMAN.
  void resumeTargets(String tenant) {
    record Work(UUID practice,ObjectNode plan) {}
    var work=db.sql("""
        select t.practice_id,t.document::text,t.version
        from ouf_onboarding.csv_term_plan t join ouf_onboarding.csv_practice p using(practice_id)
        join ouf_onboarding.onboarding_version v on v.onboarding_version_id=t.practice_id and v.state='DRAFT'
        where p.tenant_id=:tenant and t.state='REFRESHING' and jsonb_exists(t.document,'verifiedTargets')
          and (t.reason is null or t.reason='WAITING') and (t.retry_at is null or t.retry_at<=clock_timestamp())
          and coalesce(cast(t.document->>'busyUntil' as timestamptz),'-infinity')<=clock_timestamp()
        order by t.retry_at nulls first,t.practice_id limit 1
        """).param("tenant",tenant).query((r,i)->new Work(r.getObject(1,UUID.class),
            document(r.getString(2)).put("version",r.getLong(3)))).optional().orElse(null);
    if(work==null) return;
    var p=work.plan();
    var now=Instant.now();
    RowCsvTermPlan.beginAttempt(p,now);
    var until=now.plusSeconds(120);
    p.put("busyUntil",until.toString());
    RowCsvTermPlans.persist(db,work.practice(),p,false);
    p.put("version",p.required("version").asLong()+1);
    try {
      var h=head(tenant,work.practice(),false);
      UploadedFileExpiry.requireAvailable(db,h.asset());
      var context=termContext(h,h.challenge());
      RowCsvTermPlans.reopen(db,p,context);
      RowCsvTermPlans.matches(p,context);
      ObjectNode targets=p.required("verifiedTargets").deepCopy();
      var enqueue=requestTargets(h,context,targets);
      tx.executeWithoutResult(status->{
        var current=lock(h);
        UploadedFileExpiry.requireAvailable(db,current.asset());
        RowCsvTermPlans.matches(p,termContext(current,current.challenge()));
        require(Instant.now().isBefore(until),RowCsvTermPlan.CHANGED);
        var done=p.deepCopy();
        done.remove(List.of("verifiedTargets","busyUntil"));
        done.set("meaningTargets",targets);
        RowCsvTermPlan.clearWait(done);
        RowCsvTermPlans.persist(db,work.practice(),done,false);
        enqueue.run();
      });
    } catch(RuntimeException failure) {
      if(!Instant.now().isBefore(until) || RowCsvTermPlan.CHANGED.equals(failure.getMessage())) return;
      p.remove("busyUntil");
      var delay=retryDelay(failure);
      if(delay!=null) RowCsvTermPlan.pause(p,Instant.now(),delay);
      else {
        RowCsvTermPlan.clearWait(p);
        p.put("reason",failure instanceof SecurityException?"REVOKED":RowCsvTermPlan.CONTEXT);
      }
      RowCsvTermPlans.persist(db,work.practice(),p,false);
    }
  }

  /** A publication rebuilds the release within seconds. A read refused across that change is a wait, not a verdict. */
  static RowSemantic.Release steady(Supplier<RowSemantic.Release> current,java.util.function.Consumer<RowSemantic.Release> read) {
    var release=current.get();
    try { read.accept(release); }
    catch(RowDelivery.Transient wait) { throw wait; }
    catch(RuntimeException refused) {
      if(!release.equals(current.get())) throw new RowDelivery.Transient(0);
      throw refused;
    }
    return release;
  }

  static void pinTargets(ObjectNode targets,String domain,JsonNode original,RowSemantic.Release release,
                         java.util.function.Function<ObjectNode,ObjectNode> resolve) {
    var ids=new TreeSet<String>();
    ids.add(domain);
    for(var col:targets.get("columns")) ids.add(col.required("semanticId").asText());
    var refs=CsvMeaningCatalog.lookup(List.copyOf(ids),release,resolve);
    require(original.required(domain).equals(refs.path(domain)),RowCsvTermPlan.CONTEXT);
    // These terms have just been read as published. The release that the practices use is rebuilt right after.
    for(var col:targets.get("columns")) if(!refs.has(col.get("semanticId").asText())) throw new RowDelivery.Transient(0);
    for(var col:targets.get("columns")) require(("PROPERTY:"+col.get("revisionId").asText())
        .equals(refs.path(col.get("semanticId").asText()).asText()),RowCsvTermPlan.INVALID);
    // Only the generation-checked lookup proves membership, including carried-over revisions.
    targets.set("publicationSetId",release.catalog().required("publicationSetId"));
  }

  // The terminal alternative to a target proposal. Serialize both on the practice lock.
  private Map<String,Object> stopTargets(Supplier<PrincipalContext> caller,Scope scope,int expected,JsonNode args) {
    var batch=args.path("batchId").asText("");
    var reason=args.path("targetStop").asText("");
    require(batch.matches("[a-f0-9]{64}") && expected>0 && args.path("originRevision").asInt()>0
        && args.path("originBasisHash").asText("").matches("[a-f0-9]{64}")
        && Set.of("INCOMPATIBLE","CATALOG_CHANGED","VERIFICATION_FAILED").contains(reason),"ROW_ARGUMENTS");
    var key=uuid(args.required("commandKey"));
    var digest=hash(args);
    var actor=caller.get();
    return tx.execute(status->{
      var h=head(actor.tenantId(),scope.practiceRef(),true);
      proposalAuthority(actor,h,batch);
      if(!scope.analysisId().equals(h.analysis()) || !batch.equals(h.batch()) || h.withdrawn()) throw stale();
      var plan=db.sql("""
          select document::text from ouf_onboarding.csv_term_plan
          where practice_id=:p and document->'meaningTargets'->>'requestId'=:k for update
          """).param("p",h.id()).param("k",key.toString()).query(String.class).optional()
          .map(RowCsvPractice::document).orElseThrow(RowModelArchive::stale);
      if(plan.has("targetStop")) {
        if(!digest.equals(plan.path("stopDigest").textValue())) throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
      } else {
        if(h.version()!=expected || h.phase()!=Phase.CHANGES_REQUESTED || !"INVALIDATED".equals(h.challengeStatus())
            || !"REFRESHING".equals(plan.path("state").textValue()) || h.meaning()==null
            || !h.challenge().toString().equals(plan.path("challenge").textValue())
            || h.revision()!=args.required("originRevision").intValue()
            || !args.required("originBasisHash").equals(plan.at("/meaningTargets/originBasisHash"))
            || !hash(h.meaning().basis()).substring(7).equals(args.get("originBasisHash").asText())) throw stale();
        var replacement=UUID.randomUUID();
        plan.put("state","CANCELLED").put("targetStop",reason).put("stopDigest",digest)
            .put("replacementChallengeId",replacement.toString());
        if(db.sql("""
            update ouf_onboarding.csv_term_plan set version=version+1,state='CANCELLED',document=cast(:doc as jsonb)
            where plan_id=:id and practice_id=:p and state='REFRESHING'
            """).param("p",h.id()).param("id",UUID.fromString(plan.required("planId").asText()))
            .param("doc",canonical(plan)).update()!=1) throw stale();
        // Reopen with the original verified pin. Never label the previous model with the target catalog.
        var original=document(db.sql("""
            select k.document from ouf_onboarding.csv_transition t join ouf_onboarding.csv_pin k
              on k.practice_id=t.practice_id and k.version=t.pin_version
            where t.practice_id=:p and t.version=:v and t.phase='IN_REVIEW' and t.revision=:r
            """).param("p",h.id()).param("v",expected-1).param("r",h.revision()).query(String.class).single());
        if(!original.equals(h.pin())) {
          original.put("version",h.pinVersion()+1);
          savePin(h.id(),original,new RowSemantic.Release(original.get("catalog"),original.get("generation")));
        }
        saveReview(h,replacement,h.terms(),"target-stop:"+key,digest,original);
        if(!original.equals(h.pin()) || reason.equals("CATALOG_CHANGED")) requestRefresh(h);
      }
      return Map.<String,Object>of("state","TARGET_STOPPED","requestId",key.toString(),"targetStop",reason,
          "owner","HUMAN_THS","replacementChallengeId",plan.required("replacementChallengeId").asText());
    });
  }

  private Optional<ObjectNode> requestedTargets(Head h) {
    if(h.phase()!=Phase.CHANGES_REQUESTED || h.meaning()==null) return Optional.empty();
    return db.sql("""
        select (document->'meaningTargets')::text from ouf_onboarding.csv_term_plan
        where practice_id=:p and challenge_id=:c and state='REFRESHING' and jsonb_exists(document,'meaningTargets')
        """)
        .param("p",h.id()).param("c",h.challenge()).query(String.class).optional().map(RowCsvPractice::document);
  }

  CsvMeaningHistory.Plan targetPlan(CsvMeaningHistory.Plan previous,CsvMeaningHistory.Plan proposed,JsonNode requested,
      Supplier<JsonNode> snapshot,java.util.function.Function<ObjectNode,CsvMeaningHistory.Plan> validate) {
    if(!discoveryOffersEnabled) return proposed;
    var choices=snapshot.get();
    if(choices.isEmpty()) return proposed;
    var protectedOffers=CsvDiscoveryTargetBridge.reserve(previous.offers(),proposed.offers(),choices,requested);
    if(!protectedOffers.equals(proposed.offers())) proposed=validate.apply(protectedOffers);
    CsvDiscoveryTargetBridge.revisions(previous,proposed,choices);
    return proposed;
  }

  static void checkTargets(JsonNode targets,CsvMeaningHistory.Plan proposed,JsonNode catalog,String domain) {
    require(proposed!=null && domain.equals(proposed.offers().path("rowClassRef").asText())
        && targets.required("publicationSetId").equals(catalog.path("publicationSetId")),RowCsvTermPlan.CONTEXT);
    for(var col:targets.required("columns")) {
      String iri=col.required("semanticId").asText();
      require(("PROPERTY:"+col.required("revisionId").asText()).equals(proposed.references().path(iri).asText()),RowCsvTermPlan.INVALID);
      boolean offered=false;
      for(var option:proposed.offers().path("columns").path(col.get("ordinal").asInt()).path("options"))
        offered|=iri.equals(option.at("/leaf/target/propertyIri").asText())
            && "record".equals(option.at("/leaf/target/node").asText());
      require(offered,RowCsvTermPlan.INVALID);
    }
  }

  ObjectNode values(PrincipalContext actor,UUID challenge,UUID id,int from) {
    var h=valuesOwner(actor,challenge,id);
    var fresh=new boolean[1];
    var values=readings.read(new RowCsvValues.Key(h.tenant(),h.issuer(),h.subject(),h.id(),h.asset(),h.staging(),hash(h.source())),
        RowCsvValues.class,()->{
          fresh[0]=true;
          return readValues(h);
        });
    // A permission may end while the file is being read.
    if (fresh[0]) valuesOwner(actor,challenge,id);
    if (from>=h.source().at("/projection/header").size())
      throw new DomainFailure(org.springframework.http.HttpStatus.BAD_REQUEST,"CSV_VALUES_COLUMN","CSV_VALUES_COLUMN");
    return values.page(from);
  }

  private Head valuesOwner(PrincipalContext actor,UUID challenge,UUID id) {
    // The chatbot acts for the same person: what the file contains is not for it.
    if (!mcp.isBlank() && mcp.equals(actor.servicePrincipalId())) throw new SecurityException();
    var h=reviewer(actor,id);
    if (!challenge.equals(h.challenge())) {
      if (challenge(h.tenant(),challenge).filter(id::equals).isEmpty()) throw staleCard();
      throw replaced(h);
    }
    if (h.phase()==Phase.VERIFYING) throw refreshing();
    if (renewable(h) || h.phase()==Phase.STALE || "INVALIDATED".equals(h.challengeStatus())) throw staleCard();
    if (h.phase()==Phase.IN_REVIEW) mandate(h,h.batch());
    return h;
  }

  private RowCsvValues readValues(Head h) { return readFile(h,bytes->new RowCsvValues(h.source(),bytes)); }

  /** The rows of a card, or those of the last proposal without any row that can enter. */
  private record Rows(Head h,ObjectNode basis,RowCsvChoices choices,String outcome,boolean editable,ObjectNode versions) {}

  private Rows rowsOwner(PrincipalContext actor,UUID challenge,UUID id) {
    if (challenge!=null) {
      var h=valuesOwner(actor,challenge,id);
      if (h.model()==null || h.rowsHash()==null) throw staleCard();
      return new Rows(h,h.model(),h.choices(),h.rowsHash(),h.meaning()!=null && h.phase()==Phase.IN_REVIEW,null);
    }
    if (!mcp.isBlank() && mcp.equals(actor.servicePrincipalId())) throw new SecurityException();
    var h=reviewer(actor,id);
    var refused=refusedRows(h);
    if (refused.isPresent()) {
      var basis=refused.get().basis();
      return new Rows(h,basis,refused.get().answer(),null,false,refused.get().versions());
    }
    // The practice has gone on. Its card, if there is one, tells the rest.
    throw h.challenge()==null && h.phase()!=Phase.VERIFYING?staleCard():replaced(h);
  }

  private RowCsvSheet sheet(PrincipalContext actor,UUID challenge,UUID id,Rows rows) {
    var h=rows.h();
    return readings.read(new RowCsvSheet.Key(h.tenant(),h.issuer(),h.subject(),h.id(),h.asset(),h.staging(),hash(rows.basis()),rows.choices()),
        RowCsvSheet.class,()->readFile(h,bytes->{
          var sheet=new RowCsvSheet(rows.basis(),bytes,rows.choices(),h.opening()!=null);
          require(rows.outcome()==null || rows.outcome().equals(sheet.outcomeHash()),"CSV_ROWS");
          return sheet;
        }));
  }

  /**
   * How many rows enter, the others with their reasons, and what the person may still say about them. For the page of the
   * owner of the file only, and nothing is written.
   *
   * @param challenge null for a proposal without any row that can enter: it has no card
   * @param line the number of one row in the file, or null for all of them
   */
  ObjectNode rowSheet(PrincipalContext actor,UUID challenge,UUID id,Integer line) {
    var rows=rowsOwner(actor,challenge,id);
    var sheet=sheet(actor,challenge,id,rows);
    ObjectNode out;
    if (line==null) {
      out=sheet.view().deepCopy().put("editable",rows.editable());
      var file=Objects.toString(files.asset(rows.h().asset()).get("display_name"),"File CSV");
      ManagedFileService.validateFileName(file);
      out.put("fileName",file);
      if (challenge==null) {
        out.put("answerable",!out.get("questions").isEmpty()).put("basisHash",hash(rows.basis())).put("version",rows.h().version());
        for (var question:out.get("questions"))
          ((ObjectNode)question).put("version",rows.versions().path(hash(question.get("key"))).asInt());
      }
    } else {
      out=readFile(rows.h(),bytes->JSON.createObjectNode().<ObjectNode>set("item",sheet.at(line,rows.basis().get("source"),bytes)));
    }
    rowsOwner(actor,challenge,id); // A permission may end while the file is being read.
    return out;
  }

  /** The complete list of the rows that stay out, with their cells. Also after the approval. */
  byte[] rowList(PrincipalContext actor,UUID challenge,UUID id) {
    var rows=rowsOwner(actor,challenge,id);
    var sheet=sheet(actor,challenge,id,rows);
    var list=readFile(rows.h(),bytes->sheet.list(rows.basis().get("source"),bytes));
    rowsOwner(actor,challenge,id);
    return list;
  }

  private <T> T readFile(Head h,java.util.function.Function<byte[],T> reading) {
    boolean room=false;
    try {
      room=valueReadings.tryAcquire(5,java.util.concurrent.TimeUnit.SECONDS);
      if (!room) throw valuesWait();
      var store=storage.getObject();
      byte[] bytes;
      try { bytes=store.get(h.staging()); }
      catch (RuntimeException failed) {
        if (store.missing(h.staging()))
          throw new DomainFailure(org.springframework.http.HttpStatus.GONE,"CSV_FILE_GONE","CSV_FILE_GONE");
        throw valuesWait();
      }
      try { return reading.apply(bytes); }
      // The reason may quote the file: only the outcome goes on.
      catch (IllegalArgumentException different) {
        throw new DomainFailure(org.springframework.http.HttpStatus.CONFLICT,"CSV_FILE_CHANGED","CSV_FILE_CHANGED");
      }
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw valuesWait();
    } finally {
      if (room) valueReadings.release();
    }
  }

  private static DomainFailure valuesWait() {
    return new DomainFailure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"CSV_VALUES_WAIT","CSV_VALUES_WAIT",
        Map.of("retryable",true,"retryAfter",5));
  }

  // The links follow the public columns (D-192). The card and the decision read the same calculation.
  private Optional<List<RowCsvLinks.Choice>> links(Head h) {
    return linksEnabled() && h.eligible() && h.warnings()!=null && RowV2.columnPolicy(h.model())
        ?Optional.of(RowCsvLinks.choices(h.model())):Optional.empty();
  }

  // An earlier approval may have left reserved the links that its columns would open today.
  private boolean approvedLinks(Head h) {
    return db.sql("select csv_open_links_v1 from ouf_onboarding.approval_decision where challenge_id=:c")
        .param("c",h.challenge()).query((r,i)->r.getBoolean(1)).optional().orElse(false);
  }

  static void currentCard(int version,String hash,long expected,String requested) {
    if (version!=expected || !hash.equals(requested)) throw staleCard();
  }

  private static DomainFailure refreshing() {
    return new DomainFailure(org.springframework.http.HttpStatus.PRECONDITION_FAILED,
        "THS_REVIEW_STALE_CARD","THS_REVIEW_STALE_CARD",Map.of("state","VERIFYING"));
  }

  private Optional<Map<String,String>> decision(Head h) {
    return db.sql("select decided_at,actor_subject from ouf_onboarding.approval_decision where challenge_id=:c")
        .param("c",h.challenge()).query((r,i)->Map.of("outcome",h.phase().name(),
            "at",r.getTimestamp(1).toInstant().toString(),"actor",r.getString(2))).optional();
  }

  // What happened to a card that has no successor to open: a newer revision, or a proposal to be corrected.
  private DomainFailure closed(Head h,UUID challenge) {
    var closed=new LinkedHashMap<String,Object>();
    closed.put("reason",h.phase()==Phase.CURRENT?"CURRENT":h.phase()==Phase.STALE || h.phase().decided()?"STALE":"REPLACED");
    db.sql("""
        select t.recorded_at from ouf_onboarding.approval_challenge q
          join ouf_onboarding.csv_transition t on t.practice_id=q.onboarding_version_id and t.version>q.config_revision
          where q.challenge_id=:c order by t.version limit 1
        """).param("c",challenge).query((r,i)->r.getTimestamp(1).toInstant().toString()).optional()
        .ifPresent(at->closed.put("at",at));
    return new DomainFailure(org.springframework.http.HttpStatus.PRECONDITION_FAILED,
        "THS_REVIEW_STALE_CARD","THS_REVIEW_STALE_CARD",Map.of("closed",closed));
  }

  // A decided practice has no other card to approve: any earlier link leads to the outcome.
  private static DomainFailure replaced(Head h) {
    if (h.phase()==Phase.VERIFYING) return refreshing();
    if (!h.phase().decided() && (h.phase()!=Phase.IN_REVIEW || !"CREATED".equals(h.challengeStatus()))) return staleCard(h);
    return new DomainFailure(org.springframework.http.HttpStatus.PRECONDITION_FAILED,
        "THS_REVIEW_STALE_CARD","THS_REVIEW_STALE_CARD",Map.of("replacementChallengeId",h.challenge()));
  }

  // The page follows a table with choices until its next card, so it has to say why no check is running.
  private static DomainFailure staleCard(Head h) {
    return h.meaning()==null || h.refusal()==null?staleCard():new DomainFailure(org.springframework.http.HttpStatus.PRECONDITION_FAILED,
        "THS_REVIEW_STALE_CARD","THS_REVIEW_STALE_CARD",Map.of("state","STALE","message",RowRefusal.message(h.refusal())));
  }

  private static DomainFailure staleCard() {
    return new DomainFailure(org.springframework.http.HttpStatus.PRECONDITION_FAILED,
        "THS_REVIEW_STALE_CARD","THS_REVIEW_STALE_CARD");
  }

  Map<String,Object> blockReviewTerms(PrincipalContext actor,UUID challenge,UUID id,long version,Map<String,String> issues) {
    var before=reviewing(actor,challenge,id);
    if (before.version()!=version || before.phase()!=Phase.IN_REVIEW
        || !Set.of("CREATED","EXPIRED").contains(before.challengeStatus())) throw staleCard();
    long epoch=catalogEpoch(before.tenant(),false);
    var release=catalog(before);
    return blockReviewTerms(actor,before,issues,release,epoch);
  }

  private Map<String,Object> blockReviewTerms(PrincipalContext actor,Head before,Map<String,String> issues,
                                              RowSemantic.Release release,long epoch) {
    boolean repin=!release.matches(before.pin());
    if (repin && before.meaning()!=null) {
      mandate(before,before.batch());
      requestRefresh(before);
      throw refreshing();
    }
    return tx.execute(status->{
      var current=head(before.tenant(),before.id(),true);
      if (current.version()!=before.version() || catalogEpoch(current.tenant(),true)!=epoch) throw staleCard();
      current.owner(actor);
      authorize(actor,RowModelService.REVIEW,current.sourceId(),"COMMAND");
      mandate(current,current.batch());
      if (db.sql("""
          update ouf_onboarding.approval_challenge set status='INVALIDATED'
          where challenge_id=:c and status in ('CREATED','EXPIRED')
          """).param("c",current.challenge()).update()!=1) throw staleCard();
      if (repin) savePin(current.id(),current.pin().deepCopy().put("version",current.pinVersion()+1),release);
      advance(current.id(),current,Phase.STALE,termCorrection(issues),repin);
      return progress(head(before.tenant(),before.id(),false));
    });
  }

  private static String termCorrection(Map<String,String> issues) {
    var correction=JSON.createObjectNode().put("message","Verifica i riferimenti nel catalogo corrente, scegli termini "
        +"pubblicati equivalenti con etichetta italiana e sottoponi una nuova revisione della stessa tabella.");
    correction.set("termVerificationIssues",JSON.valueToTree(issues));
    return canonical(correction);
  }

  Map<String,Object> setReviewTermWait(PrincipalContext actor,UUID challenge,UUID id,long version,Map<String,String> issues) {
    var before=reviewing(actor,challenge,id);
    return tx.execute(status->{
      var current=head(before.tenant(),id,true);
      if (current.version()!=version || current.phase()!=Phase.IN_REVIEW || !challenge.equals(current.challenge())
          || !Set.of("CREATED","EXPIRED").contains(current.challengeStatus())) throw staleCard();
      current.owner(actor);
      authorize(actor,RowModelService.REVIEW,current.sourceId(),"COMMAND");
      mandate(current,current.batch());
      var waiting=issues==null?null:JSON.<ObjectNode>valueToTree(issues);
      if (Objects.equals(waiting,current.termWait())) return progress(current);
      db.sql("update ouf_onboarding.approval_challenge set csv_term_wait=cast(:issues as jsonb) where challenge_id=:c")
          .param("issues",waiting==null?null:canonical(waiting),java.sql.Types.VARCHAR).param("c",challenge).update();
      return progress(head(before.tenant(),id,false));
    });
  }

  static java.sql.Timestamp consentLimit(JsonNode value,Instant now) {
    if(value!=null && value.isNull()) return null;
    if(value==null || !value.isTextual() || !value.textValue().endsWith("Z")) throw staleCard();
    try {
      var end=OffsetDateTime.parse(value.textValue()).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
      if(!end.isAfter(now)) throw staleCard();
      return java.sql.Timestamp.from(end);
    } catch(DateTimeException invalid) { throw staleCard(); }
  }

  Map<String,Object> decide(PrincipalContext actor,UUID challenge,UUID id,String action,Decision decision,String auth) {
    var h=reviewing(actor,challenge,id);
    if (renewable(h)) throw replaced(replaceExpired(h));
    if (h.phase()!=Phase.IN_REVIEW || h.expired() || !"CREATED".equals(h.challengeStatus())
        || !Set.of("changes","reject","confirm").contains(action) || decision.comparisonFingerprint()!=null) {
      if ("confirm".equals(action)) throw staleCard();
      throw stale();
    }
    if ("confirm".equals(action))
      currentCard(h.version(),configuration(h),decision.expectedVersion(),decision.configurationHash());
    else if (h.version()!=decision.expectedVersion() || !configuration(h).equals(decision.configurationHash())) throw stale();
    boolean changes="changes".equals(action);
    boolean confirm="confirm".equals(action);
    if (termPublication(h)) throw refreshing();
    if (confirm && h.meaning()!=null && !snapshot(h).settled()) throw meaningRequired();
    if (confirm && !duplicate(h)) {
      ensureSize(h);
      excess(h).ifPresent(excess->{
        throw new DomainFailure(org.springframework.http.HttpStatus.CONFLICT,RowCsvCapacity.EXCEEDED,excess.message(),
            Map.of("capacity",excess.card(h.model())));
      });
    }
    var linked=confirm?links(h).map(choices->RowCsvLinks.shown(h.model(),choices)).orElse(Set.of()):Set.<Integer>of();
    boolean links=!linked.isEmpty();
    if (links && mcp.equals(actor.servicePrincipalId())) throw new SecurityException();
    // What the page has shown is what gets published: any difference is read again by the person.
    if (confirm && !linked.equals(new HashSet<>(Objects.requireNonNullElse(decision.shownLinkOrdinals(),List.of()))))
      throw new DomainFailure(org.springframework.http.HttpStatus.PRECONDITION_FAILED,
          "THS_REVIEW_STALE_CARD","THS_REVIEW_STALE_CARD",Map.of("linksChanged",true));
    if (confirm && h.opening()!=null && versions!=null && !duplicate(h)) {
      // The published version may have been replaced while the card was open.
      if (CsvVersions.replaces(h.opening())) versions.base(owner(h),h.opening().get("destination"));
      var version=versions.ready(h.id(),h.revision());
      // A distinct answer: nothing of the published list is in this file.
      if (version.pin().path("confirmReplacement").asBoolean() && !Boolean.TRUE.equals(decision.confirmReplacement()))
        throw new DomainFailure(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,"CSV_REPLACEMENT_CONFIRMATION",
            "Stai sostituendo un elenco con un altro completamente diverso? Confermalo prima di approvare.");
    }
    String notes=changes?notes(h.model(),decision.reviewFeedback()):null;
    long epoch=confirm?catalogEpoch(h.tenant(),false):0;
    if (confirm && !reviewBindingsMatch(h,catalog(h))) throw staleCard();
    var decisionId=UUID.randomUUID();
    var route=confirm?execution.rehearsalRoute(h.tenant(),h.sourceId()):null;
    var problem=confirm?rehearse(h,h.terms(),challenge,decisionId,h.version(),route,links):null;
    if (confirm && !reviewBindingsMatch(h,catalog(h))) throw staleCard();
    if (changes) live(h);
    return tx.execute(status->{
      var current=lock(h);
      if (termPublication(current)) throw refreshing();
      if (confirm && (current.termWait()!=null || catalogEpoch(h.tenant(),true)!=epoch)) throw staleCard();
      if (links && (!challenge.equals(current.challenge()) || !configuration(current).equals(decision.configurationHash())))
        throw staleCard();
      if (changes || confirm) mandate(h,h.batch());
      authorize(actor,RowModelService.REVIEW,h.sourceId(),"COMMAND");
      // Refusing the practice is the only decision left on a content that is already published.
      if ((confirm || changes) && duplicate(current)) return progress(current);
      if(problem!=null) return correct(h,problem);
      if (db.sql("""
          update ouf_onboarding.approval_challenge set status=:status,
            confirmed_at=case when :confirmed then clock_timestamp() else null end
          where challenge_id=:c and status='CREATED' and configuration_hash=:h and config_revision=:v
            and expires_at>clock_timestamp() and onboarding_version_id=:p
          """).param("status",confirm?"CONFIRMED":"CANCELLED").param("confirmed",confirm)
          .param("c",challenge).param("h",configuration(h)).param("v",h.version()).param("p",id).update()!=1) throw stale();
      db.sql("""
          insert into ouf_onboarding.approval_decision(decision_id,challenge_id,onboarding_version_id,actor_subject,
            decision,target_hash,authentication_context_ref,review_outcome,review_feedback,config_revision,consent_until,csv_open_links_v1)
          values(:id,:c,:p,:s,:decision,:h,:auth,:outcome,cast(:notes as jsonb),:v,:consent,:links)
          """).param("id",decisionId).param("c",challenge).param("p",id).param("s",actor.subjectId())
          .param("h",configuration(h)).param("auth",auth).param("v",h.version())
          .param("consent",confirm?consentLimit(decision.consentExpiresAt(),Instant.now()):null,java.sql.Types.TIMESTAMP)
          .param("links",links?Boolean.TRUE:null,java.sql.Types.BOOLEAN)
          .param("decision",confirm?"APPROVE":"REJECT")
          .param("outcome",changes?"CHANGES_REQUESTED":null,java.sql.Types.VARCHAR)
          .param("notes",notes,java.sql.Types.VARCHAR).update();
      if (confirm && CodelistPractice.present(h.model())) {
        CodelistReview.summaries(db,id,h.model());
        CodelistReview.approve(db,id,h.model(),decisionId,h.version());
      }
      advance(h,confirm?Phase.APPROVED:changes?Phase.CHANGES_REQUESTED:Phase.REJECTED);
      if(confirm) db.sql("insert into ouf_onboarding.csv_execution(practice_id,challenge_id,binding,routes_binding) values(:p,:c,:old,:b)")
          .param("old",route.previous()).param("b",route.binding()).param("p",h.id()).param("c",challenge).update();
      return progress(head(h.tenant(),id,false));
    });
  }

  static String notes(JsonNode model,List<Feedback> feedback) {
    require(feedback!=null && !feedback.isEmpty() && feedback.size()<=128,"ONB_REVIEW_FEEDBACK_INVALID");
    var fields=RowModel.index(model.at("/plan/leaves"),"field");
    var groups=RowModel.index(model.at("/plan/groups"),"id");
    var seen=new HashSet<List<String>>();
    for (var note:feedback) {
      require(note!=null && note.target()!=null && note.section()!=null &&
          switch (note.section()) {
            case "FIELD" -> fields.containsKey(note.target());
            case "IDENTITY" -> groups.containsKey(note.target());
            case "SEMANTIC" -> "grain".equals(note.target());
            default -> false;
          } && seen.add(List.of(note.section(),note.target())) && note.validNote(),
          "ONB_REVIEW_FEEDBACK_INVALID");
    }
    JsonNode entries=JSON.valueToTree(feedback);
    require(canonical(entries).getBytes(StandardCharsets.UTF_8).length<=48*1024,"ONB_REVIEW_FEEDBACK_TOO_LARGE");
    return canonical(entries);
  }
}
