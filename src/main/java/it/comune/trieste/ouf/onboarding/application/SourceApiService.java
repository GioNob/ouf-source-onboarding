package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Function;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Owner of the API source registration (ouf.source-api.v1 §3, §4 and §7): catalogue, prepare and read.
 * The chatbot never supplies an endpoint or a credential; only the governed bindingRef reaches the Gateway.
 */
@Service
public class SourceApiService {
  /** Closed reason vocabulary for the MCP binary (§6). The MCP materializes {@code next} from it. */
  public static final String COLLECTION_AVAILABLE = "SOURCE_API_COLLECTION_AVAILABLE",
      COLLECTION_SELECTION_REQUIRED = "SOURCE_API_COLLECTION_SELECTION_REQUIRED", ALL_BOUND = "SOURCE_API_ALL_BOUND",
      NO_COLLECTION = "SOURCE_API_NO_COLLECTION", PREPARED_READY = "SOURCE_API_PREPARED_READY",
      REJECTED_EXTRACTION = "SOURCE_API_REJECTED_EXTRACTION", REJECTED_SOURCE = "SOURCE_API_REJECTED_SOURCE";
  static final Set<String> FORBIDDEN = Set.of("url","origin","endpoint","credential","credentials","credentialref",
      "token","password","passwd","passphrase","headers","authorization","proxyauthorization","secret","secretref",
      "clientsecret","apitoken","oauthtoken","bearertoken","accesstoken","refreshtoken","apikey","xapikey",
      "privatekey","cookie","setcookie","username","userinfo");
  private static final java.util.regex.Pattern SECRET_VALUE = java.util.regex.Pattern.compile(
      "(?i)(?:^|[\\s;,])(?:bearer|basic)\\s+\\S|(?:api[_ -]?key|access[_ -]?token|password|secret|credential|authorization)\\s*[:=]\\s*\\S"
      +"|-----BEGIN [A-Z ]*PRIVATE KEY-----|(?:^|\\W)eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+|secret://");
  private static final Set<String> PREPARE_KEYS = Set.of("bindingRef","collection","sourceId","name","owner","extraction","commandKey");
  private static final String SOURCE_ID = "^[a-z0-9][a-z0-9-]{0,159}$";
  private static final int SCHEMA_ATTEMPTS = 4; // the first read plus at most three retries (§3.2)

  @org.springframework.beans.factory.annotation.Autowired private SourceApiRecovery recovery;
  private final JdbcClient db;
  private final ObjectMapper json;
  private final CanonicalHash hashes;
  private final TransactionTemplate tx;
  private final SourceColumnIdentity columns;
  private final ObjectProvider<SourceApiFetchPort> fetch;
  @org.springframework.beans.factory.annotation.Autowired private ManagedPreviewPaging paging;
  private final String defaultOwner;
  @Value("${ouf.onboarding.source-api.time-zone:UTC}") private String timeZone;
  @org.springframework.beans.factory.annotation.Autowired private SourceApiInstallation installation;
  Map<String,Object> compile(Map<String,Object> configuration,Map<String,Object> row) {
    return SourceApiCompilation.compile(configuration,row,SourceApiCompilation.Policy.defaults(timeZone));
  }
  static Map<String,Object> mappingProfile(Map<String,Object> row) {
    var unit=ManagedReviewSnapshot.object(row.get("unit_profile"));
    return Map.of("format","COLLECTION","profile_id",row.get("profile_id"),"version",row.get("profile_version"),"inferred_schema",unit.get("columns"));
  }
  Map<String,Object> retained(String source,SourceUnitProfiles.Reference pin) {
    if(pin==null) throw failure(HttpStatus.CONFLICT,"ONB_UNIT_SELECTION_CHANGED",false);
    var row=snapshot(pin.profileId()).orElseThrow(()->failure(HttpStatus.NOT_FOUND,"ONB_FILE_PROFILE_NOT_FOUND",false));
    if(!source.equals(row.get("source_id")) || !"READY".equals(row.get("status"))
        || !pin.asMap().equals(result(row).get("unitProfileRef")))
      throw failure(HttpStatus.CONFLICT,"ONB_UNIT_SELECTION_CHANGED",false);
    return row;
  }
  void requireSourceOwner(String tenant,String subject,String source) {
    if(!ownsSource(tenant,subject,source)) throw failure(HttpStatus.FORBIDDEN,"ONB_API_AUTHORIZATION_DENIED",false);
  }
  boolean ownsSource(String tenant,String subject,String source) {
    return db.sql("select exists(select 1 from ouf_onboarding.api_unit_registration where tenant_id=:t and registered_by=:u and source_id=:s)")
        .param("t",tenant).param("u",subject).param("s",source).query(Boolean.class).single();
  }

  public SourceApiService(JdbcClient db, ObjectMapper json, CanonicalHash hashes, TransactionTemplate tx,
      ObjectProvider<SourceApiFetchPort> fetch, @Value("${ouf.onboarding.default-owner:}") String defaultOwner) {
    this.db = db; this.json = json; this.hashes = hashes; this.tx = tx; this.fetch = fetch;
    this.columns=new SourceColumnIdentity(db,tx);
    this.defaultOwner = defaultOwner == null ? "" : defaultOwner.strip();
  }

  // ---------------------------------------------------------------- catalogue

  public Map<String,Object> collections(String tenant, String subject, String bindingRef, int limit, String after, String correlation) {
    requireActor(tenant, subject);
    requireBinding(bindingRef);
    if (limit < 1 || limit > 50 || after != null && !after.matches(SourceApiSchema.COLLECTION_PATTERN))
      throw new DomainFailure(HttpStatus.BAD_REQUEST, "ONB_API_PAGE_INVALID", "Invalid catalogue page");
    if (defaultOwner.isEmpty() || defaultOwner.length() > 256)
      throw failure(HttpStatus.SERVICE_UNAVAILABLE, "ONB_API_DEFAULT_OWNER_REQUIRED", false);
    var entries = readCatalogue(tenant, bindingRef, correlation);
    var bound = new HashMap<String,Map<String,Object>>();
    db.sql("select collection,source_id,registered_by from ouf_onboarding.api_unit_registration where tenant_id=:t and binding_ref=:b")
        .param("t", tenant).param("b", bindingRef).query().listOfRows().forEach(row -> bound.put((String)row.get("collection"), row));
    long unbound = entries.stream().filter(e -> !bound.containsKey(e.collection())).count();
    var page = entries.stream().filter(e -> after == null || e.collection().compareTo(after) > 0).toList();
    // next-step.v1 allows four alternatives including continuation. End the page at the last advertised choice.
    int count = Math.min(limit, page.size());
    if (count > 4 || count == 4 && page.size() > 4) count = 3;
    boolean more = page.size() > count;
    var items = new ArrayList<Map<String,Object>>();
    for (var entry : page.subList(0, count)) {
      var item = new LinkedHashMap<String,Object>();
      item.put("collection", entry.collection());
      item.put("title", entry.title());
      item.put("schemaVersion", entry.schemaVersion());
      item.put("fieldsSha256", entry.fieldsSha256());
      item.put("deltaModes", entry.deltaModes());
      item.put("defaultMode", entry.defaultMode());
      item.put("deletions", entry.deletions());
      if (entry.maxLateness() != null) item.put("maxLateness", entry.maxLateness());
      if (entry.retention() != null) item.put("retention", entry.retention());
      if (entry.retainedFromDeclared()) item.put("retainedFrom", entry.retainedFrom());
      item.put("epoch", entry.epoch());
      var registration = bound.get(entry.collection());
      item.put("bound", registration != null);
      // boundSourceId only after the resource check (§7).
      if (registration != null && subject.equals(registration.get("registered_by"))) item.put("boundSourceId", registration.get("source_id"));
      if (registration == null) item.put("prepareArguments", prepareArguments(tenant, bindingRef, entry));
      items.add(item);
    }
    var out = new LinkedHashMap<String,Object>();
    out.put("schema", "ouf.source-api-collections.v1");
    out.put("bindingRef", bindingRef);
    out.put("collections", items);
    out.put("nextCursor", more ? items.getLast().get("collection") : null);
    out.put("hasMore", more);
    out.put("catalogue", Map.of("total", entries.size(), "unbound", unbound));
    out.put("workflowState", "COLLECTIONS");
    out.put("reasonCode", entries.isEmpty() ? NO_COLLECTION : unbound == 0 ? ALL_BOUND : unbound == 1 ? COLLECTION_AVAILABLE : COLLECTION_SELECTION_REQUIRED);
    return out;
  }

  /** Deterministic owner-derived arguments (§3): slug unique in the installation, title, default owner. */
  Map<String,Object> prepareArguments(String tenant, String bindingRef, SourceApiSchema.Entry entry) {
    String binding = bindingRef.substring("gateway://sources/".length());
    String stem = ("api-" + binding + "-" + entry.collection()).replace('_', '-');
    String identity=tenant + "\n" + bindingRef + "\n" + entry.collection();
    String slug=stem+"-"+digest(identity).substring(0,16);
    for(int suffix=1; db.sql("select exists(select 1 from ouf_onboarding.source where source_id=:s)").param("s",slug).query(Boolean.class).single();suffix++) {
      if(suffix>128) throw failure(HttpStatus.CONFLICT,"ONB_API_SOURCE_ID_UNAVAILABLE",false);
      slug=stem+"-"+digest(identity+"\n"+suffix).substring(0,16);
    }
    var out = new LinkedHashMap<String,Object>();
    out.put("bindingRef", bindingRef);
    out.put("collection", entry.collection());
    out.put("sourceId", slug);
    var title = entry.title().length() > 256 ? entry.title().substring(0, 256) : entry.title();
    out.put("name", opaqueCredential(title) ? "Collezione " + entry.collection() : title);
    out.put("owner", defaultOwner);
    return out;
  }

  // ---------------------------------------------------------------- prepare

  public Map<String,Object> prepare(String tenant, String subject, JsonNode args, String correlation) {
    requireActor(tenant, subject);
    return prepare(tenant, subject, args, correlation, () -> {});
  }

  public Map<String,Object> prepare(String tenant, String subject, JsonNode args, String correlation, Runnable authorize) {
    requireActor(tenant, subject);
    var request = prepareRequest(args);
    String requestHash = hashes.of(request.canonical());
    var prior = command(tenant, subject, request.commandKey());
    if (prior.isPresent()) return replay(prior.get(), requestHash);
    var scope=Map.<String,Object>of("t",tenant,"u",subject,"k",request.commandKey());
    db.sql("""
        insert into ouf_onboarding.api_prepare_intent(tenant_id,subject_id,command_key,source_id,request_hash)
        values(:t,:u,:k,:s,:h) on conflict do nothing
        """).params(scope).param("s",request.sourceId()).param("h",requestHash).update();
    checkIntent(scope,requestHash);
    try {
      return prepareAdmitted(tenant,subject,request,requestHash,scope,correlation,authorize);
    } catch (DomainFailure problem) {
      return reconcileFailure(tenant,subject,request,requestHash,scope,authorize,problem);
    }
  }

  private Map<String,Object> reconcileFailure(String tenant,String subject,PrepareRequest request,String requestHash,
      Map<String,Object> scope,Runnable authorize,DomainFailure problem) {
    // An authority change during a fetch may be observed even when the domain transaction rolled back.
    UUID key=request.commandKey();
    record Outcome(Map<String,Object> receipt,DomainFailure error) {}
    Outcome outcome=tx.execute(status -> {
      lock("api-command:" + tenant + "\n" + subject + "\n" + key);
      DomainFailure observed=problem;
      boolean allowed=true;
      try { authorize.run(); }
      catch (DomainFailure denied) { observed=denied; allowed=false; }
      var winner=command(tenant,subject,key);
      if (winner.isPresent()) return allowed ? new Outcome(replay(winner.get(),requestHash),null) : new Outcome(null,observed);
      if (allowed) checkIntent(scope,requestHash);
      var properties=new LinkedHashMap<>(observed.properties());
      if (Boolean.TRUE.equals(properties.get("retryable")) && properties.get("retryAfter") instanceof Number delay) {
        var arguments=new LinkedHashMap<>(request.canonical());
        arguments.put("commandKey",key.toString());
        properties.put("next",SourceApiNext.poll(SourceApiNext.PREPARE,arguments,observed.code(),properties.get("deadline"),delay.longValue()));
        observed=new DomainFailure(observed.status(),observed.code(),observed.getMessage(),properties);
      }
      boolean resumable=Boolean.TRUE.equals(observed.properties().get("retryable"))
          || Set.of("ONB_API_FETCH_PAUSED","ONB_API_AUTHORIZATION_DENIED","ONB_SOURCE_API_RECEIPT_INVALID").contains(observed.code());
      db.sql("""
          update ouf_onboarding.api_prepare_intent set error_code=:code,error_status=:status,
            resumable=:resumable,error_properties=cast(:properties as jsonb)
          where tenant_id=:t and subject_id=:u and command_key=:k and (error_code is null or resumable)
          """).params(scope).param("resumable",resumable).param("properties",write(observed.properties()))
          .param("code",observed.code()).param("status",observed.status().value()).update();
      return new Outcome(null,observed);
    });
    if (outcome.error()!=null) throw outcome.error();
    return outcome.receipt();
  }

  private Map<String,Object> prepareAdmitted(String tenant,String subject,PrepareRequest request,String requestHash,
      Map<String,Object> scope,String correlation,Runnable authorize) {
    var read=readSchema(tenant,request.bindingRef(),request.collection(),correlation);
    var extraction = SourceApiReadiness.normalize(request.extraction(), read.entry());
    String fields = SourceApiSchema.fieldsSha256(read.schema().fields(), hashes);
    return tx.execute(status -> {
      lock("api-command:" + tenant + "\n" + subject + "\n" + request.commandKey());
      lock("api-source:" + request.sourceId());
      lock("api-pair:" + tenant + "\n" + request.bindingRef() + "\n" + request.collection());
      authorize.run();
      var again = command(tenant, subject, request.commandKey());
      if (again.isPresent()) return replay(again.get(), requestHash);
      checkIntent(scope,requestHash);
      var registration = db.sql("select source_id,registered_by from ouf_onboarding.api_unit_registration where tenant_id=:t and binding_ref=:b and collection=:c")
          .param("t", tenant).param("b", request.bindingRef()).param("c", request.collection()).query().listOfRows();
      boolean boundElsewhere = !registration.isEmpty() && (!request.sourceId().equals(registration.getFirst().get("source_id"))
          || !subject.equals(registration.getFirst().get("registered_by")));
      boolean sourceIdTaken = registration.isEmpty() && db.sql("select exists(select 1 from ouf_onboarding.source where source_id=:s)")
          .param("s", request.sourceId()).query(Boolean.class).single();
      var readiness = SourceApiReadiness.evaluate(read.entry(), read.schema(), extraction, boundElsewhere, sourceIdTaken, installation.guarantees(request.bindingRef()));
      if (readiness.ready() && registration.isEmpty()) {
        var metadata = Map.of("apiBindingRef", request.bindingRef(), "apiCollection", request.collection(), "apiTenantId", tenant);
        int inserted=db.sql("insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref,metadata) values(:s,:n,'EXTERNAL_API','PULL',:o,cast(:m as jsonb)) on conflict(source_id) do nothing")
            .param("s", request.sourceId()).param("n", request.name()).param("o", request.owner()).param("m", write(metadata)).update();
        if (inserted==0) {
          sourceIdTaken=true;
          readiness=SourceApiReadiness.evaluate(read.entry(),read.schema(),extraction,false,true,installation.guarantees(request.bindingRef()));
        }
      }
      var stored = new LinkedHashMap<String,Object>(extraction);
      stored.put("deletions", read.entry().deletions());
      stored.put("bootstrap", readiness.bootstrap());
      int version = db.sql("select coalesce(max(profile_version),0)+1 from ouf_onboarding.api_unit_snapshot where tenant_id=:t and binding_ref=:b and collection=:c")
          .param("t", tenant).param("b", request.bindingRef()).param("c", request.collection()).query(Integer.class).single();
      UUID profileId = UUID.randomUUID();
      var unit = unitProfile(profileId, version, request, read, extraction, readiness);
      var readinessView = readinessView(readiness, request, read, extraction, boundElsewhere, sourceIdTaken);
      db.sql("""
          insert into ouf_onboarding.api_unit_snapshot(profile_id,tenant_id,binding_ref,collection,source_id,profile_version,prepared_by,
            schema_version,fields_sha256,epoch,source_schema,unit_profile,schema_hash,extraction,readiness,status)
          values(:p,:t,:b,:c,:s,:v,:u,:sv,:f,:e,cast(:raw as jsonb),cast(:unit as jsonb),:h,cast(:x as jsonb),cast(:r as jsonb),:st)
          """).param("p", profileId).param("t", tenant).param("b", request.bindingRef()).param("c", request.collection())
          .param("s", request.sourceId()).param("v", version).param("u", subject).param("sv", read.schema().schemaVersion())
          .param("f", fields).param("e", read.entry().epoch(), java.sql.Types.VARCHAR).param("raw", write(Map.of("entry", read.entry().raw(), "bindingTitle", installation.title(request.bindingRef()), "snapshotGuarantees", installation.guarantees(request.bindingRef()), "schema", read.schema().raw())))
          .param("unit", write(unit)).param("h", unit.get("schemaHash")).param("x", write(stored)).param("r", write(readinessView))
          .param("st", readiness.status()).update();
      if (readiness.ready()) columns.api(tenant,request.sourceId(),profileId);
      if (readiness.ready() && registration.isEmpty()) {
        db.sql("insert into ouf_onboarding.api_unit_registration(tenant_id,binding_ref,collection,source_id,registered_by,first_profile_id) values(:t,:b,:c,:s,:u,:p)")
            .param("t", tenant).param("b", request.bindingRef()).param("c", request.collection()).param("s", request.sourceId())
            .param("u", subject).param("p", profileId).update();
      }
      db.sql("insert into ouf_onboarding.api_prepare_command(tenant_id,subject_id,command_key,request_hash,profile_id) values(:t,:u,:k,:h,:p)")
          .param("t", tenant).param("u", subject).param("k", request.commandKey()).param("h", requestHash).param("p", profileId).update();
      return result(snapshot(profileId).orElseThrow());
    });
  }

  void registerProjection(String tenant,String source,UUID profile,SourceApiSchemaV2.Projection projection) {
    columns.projection(tenant,source,profile,projection);
  }

  record PrepareRequest(String bindingRef, String collection, String sourceId, String name, String owner, JsonNode extraction,
                        UUID commandKey, Map<String,Object> canonical) {}

  PrepareRequest prepareRequest(JsonNode args) {
    if (args == null || !args.isObject()) throw new IllegalArgumentException("Invalid prepare arguments");
    forbidPreparePlaintext(args);
    for (var names = args.fieldNames(); names.hasNext();) if (!PREPARE_KEYS.contains(names.next())) throw new IllegalArgumentException("Invalid prepare arguments");
    String binding = SourceApiSchema.text(args, "bindingRef"), collection = SourceApiSchema.text(args, "collection"),
        source = SourceApiSchema.text(args, "sourceId"), name = SourceApiSchema.text(args, "name"),
        owner = SourceApiSchema.text(args, "owner"), key = SourceApiSchema.text(args, "commandKey");
    requireBinding(binding);
    if (collection == null || !collection.matches(SourceApiSchema.COLLECTION_PATTERN) || source == null || !source.matches(SOURCE_ID)
        || name == null || name.isBlank() || name.length() > 256 || name.indexOf(0)>=0 || owner == null || owner.isBlank() || owner.length() > 256 || owner.indexOf(0)>=0)
      throw new IllegalArgumentException("Invalid prepare arguments");
    UUID commandKey = canonicalUuid4(key);
    JsonNode extraction = args.get("extraction");
    SourceApiReadiness.validateExtraction(extraction);
    @SuppressWarnings("unchecked") Map<String,Object> canonical = new TreeMap<>(json.convertValue(args, Map.class));
    canonical.remove("commandKey");
    return new PrepareRequest(binding, collection, source, name, owner, extraction, commandKey, canonical);
  }

  public static void forbidPlaintextArguments(JsonNode node) { forbidPlaintext(node); }

  public static void forbidPreparePlaintext(JsonNode args) {
    forbidPlaintext(args);
    if (args == null) return;
    if (opaqueCredential(args.path("name").textValue()) || opaqueCredential(args.path("owner").textValue()))
      throw failure(HttpStatus.UNPROCESSABLE_ENTITY, "ONB_API_PLAINTEXT_FORBIDDEN", false);
  }

  public static void forbidRegistrationPlaintext(JsonNode node) {
    var arguments = ((com.fasterxml.jackson.databind.node.ObjectNode)node).deepCopy();
    var endpoint = arguments.remove("endpoint");
    forbidPlaintext(arguments);
    forbidPlaintext(endpoint);
  }

  public static UUID commandKey(String key) { return canonicalUuid4(key); }

  /** ONB_API_PLAINTEXT_FORBIDDEN at any depth, before any other validation (§3.1). */
  static void forbidPlaintext(JsonNode node) {
    if (node == null) return;
    if (node.isObject()) {
      for (var names = node.fieldNames(); names.hasNext();) {
        String name = names.next();
        if (FORBIDDEN.contains(name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "")))
          throw failure(HttpStatus.UNPROCESSABLE_ENTITY, "ONB_API_PLAINTEXT_FORBIDDEN", false);
      }
      node.elements().forEachRemaining(SourceApiService::forbidPlaintext);
    } else if (node.isArray()) node.elements().forEachRemaining(SourceApiService::forbidPlaintext);
    else if (node.isTextual() && sensitiveValue(node.textValue()))
      throw failure(HttpStatus.UNPROCESSABLE_ENTITY, "ONB_API_PLAINTEXT_FORBIDDEN", false);
  }

  private static boolean sensitiveValue(String value) {
    if (SECRET_VALUE.matcher(value).find()) return true;
    if (!value.regionMatches(true, 0, "http://", 0, 7) && !value.regionMatches(true, 0, "https://", 0, 8))
      return false;
    return value.indexOf('@') >= 0 || value.indexOf('?') >= 0 || value.indexOf('#') >= 0
        || SECRET_VALUE.matcher(java.net.URLDecoder.decode(value.replace("+", "%2B").replaceAll("%(?![0-9a-fA-F]{2})", "%25"),
            StandardCharsets.UTF_8)).find();
  }

  // Row-model IRIs can contain fragments and @UUID pins. Inspect credential material
  // without confusing these references with user-provided endpoint URLs.
  static void checkOutcomeMetadata(JsonNode event,JsonNode mapping) {
    var fields=RowModel.index(mapping.required("include"),"field").keySet();
    for (var section:event.properties()) {
      if (!Set.of("measures","reviews","anomalies").contains(section.getKey()) || !section.getValue().isArray()) {
        checkRowMetadata(section.getValue());
        continue;
      }
      for (var item:section.getValue()) {
        if (!item.isObject()) throw new IllegalArgumentException("REPORT_FIELD");
        if (!item.path("field").isTextual() || !fields.contains(item.get("field").textValue()))
          throw new IllegalArgumentException("REPORT_FIELD");
        for (var part:item.properties()) if (!"field".equals(part.getKey())) checkRowMetadata(part.getValue());
      }
    }
  }

  static void checkRowMetadata(JsonNode node) {
    if (node.isTextual() && SECRET_VALUE.matcher(node.textValue()).find())
      throw new IllegalArgumentException("ONB_API_PLAINTEXT_FORBIDDEN");
    if (node.isContainerNode()) node.forEach(SourceApiService::checkRowMetadata);
  }

  private static boolean opaqueCredential(String value) {
    return value != null && SourceApiFileCustody.validSecret(value.strip().getBytes(StandardCharsets.UTF_8));
  }

  record SchemaRead(SourceApiSchema.Entry entry, SourceApiSchema.Schema schema) {}

  /** The catalogue entry and /schema must agree on schemaVersion and fieldsSha256; otherwise retry, then UNSTABLE. */
  SchemaRead readSchema(String tenant,String bindingRef, String collection, String correlation) {
    for (int attempt = 1; attempt <= SCHEMA_ATTEMPTS; attempt++) {
      var entry = readCatalogue(tenant, bindingRef, correlation).stream()
          .filter(e -> e.collection().equals(collection)).findFirst()
          .orElseThrow(() -> failure(HttpStatus.NOT_FOUND, "ONB_API_COLLECTION_NOT_FOUND", false));
      var schema = read(tenant, bindingRef, Map.of("resource","SCHEMA","collection",collection), correlation, body -> {
        var parsed = SourceApiSchema.schema(body, collection, json);
        if (!SourceApiSchema.fieldsSha256(parsed.fields(), hashes).equals(parsed.fieldsSha256()))
          throw new SourceApiSchema.Unreadable();
        return parsed;
      });
      if (schema.raw().get("epoch") != null && entry.epoch() != null && !entry.epoch().equals(schema.raw().get("epoch"))) continue;
      if (Objects.equals(entry.schemaVersion(), schema.schemaVersion()) && Objects.equals(entry.fieldsSha256(), schema.fieldsSha256()))
        return new SchemaRead(entry, schema);
    }
    throw failure(HttpStatus.CONFLICT, "ONB_API_SCHEMA_UNSTABLE", false);
  }

  List<SourceApiSchema.Entry> readCatalogue(String tenant, String bindingRef, String correlation) {
    return read(tenant, bindingRef, Map.of("resource","COLLECTIONS"), correlation, body -> SourceApiSchema.catalogue(body, json));
  }

  // Use the same fenced metadata read and incident budget as v1. No instance route.
  JsonNode schemaMetadata(String tenant, String binding, String collection, String correlation) {
    return read(tenant, binding, Map.of("resource","SCHEMA","collection",collection), correlation, Function.identity(),true);
  }

  private <T> T read(String tenant, String bindingRef, Map<String,Object> parameters, String correlation, Function<JsonNode,T> parse) {
    return read(tenant,bindingRef,parameters,correlation,parse,false);
  }

  private <T> T read(String tenant,String bindingRef,Map<String,Object> parameters,String correlation,
                     Function<JsonNode,T> parse,boolean exact) {
    var port = fetch.getIfAvailable();
    if (port == null) throw failure(HttpStatus.SERVICE_UNAVAILABLE, "ONB_API_FETCH_UNCONFIGURED", false);
    var rejected = new java.util.concurrent.atomic.AtomicBoolean();
    try {
      port.requireTenant(tenant);
      return recovery.fetch(tenant,bindingRef,parameters.get("resource")+"/"+parameters.getOrDefault("collection",""), () -> {
        SourceApiFetchPort.Response response;
        try { response = port.fetch(bindingRef, parameters, correlation); }
        catch (SourceApiFetchPort.Failure failure) {
          rejected.set(SourceApiFetchPort.Failure.CREDENTIAL_REJECTED.equals(failure.reason()));
          throw failure;
        }
        try { return parse.apply(decode(response,exact)); }
        catch (java.io.IOException | IllegalArgumentException | ClassCastException unreadable) {
          throw new SourceApiSchema.Unreadable();
        }
      });
    } catch (SourceApiFetchPort.Failure failure) {
      throw switch (failure.code()) {
        case "SOURCE_RESPONSE_INVALID" -> failure(HttpStatus.BAD_GATEWAY, failure.code(), false);
        case "SOURCE_REQUEST_REJECTED" -> failure(HttpStatus.UNPROCESSABLE_ENTITY, failure.code(), false);
        case "SOURCE_ADMISSION_DENIED" -> failure(HttpStatus.FORBIDDEN, failure.code(), false);
        case "SOURCE_REQUEST_INVALID" -> failure(HttpStatus.BAD_REQUEST, failure.code(), false);
        case "SOURCE_BINDING_NOT_ALLOWED" -> failure(HttpStatus.NOT_FOUND, "ONB_API_BINDING_NOT_FOUND", false);
        case "SOURCE_CREDENTIAL_REJECTED" -> failure(HttpStatus.BAD_GATEWAY, "ONB_API_SOURCE_CREDENTIAL_REJECTED", false);
        default -> failure(HttpStatus.UNPROCESSABLE_ENTITY, SourceApiSchema.Unreadable.CODE, false);
      };
    } catch (SourceApiSchema.Unreadable unreadable) {
      throw failure(HttpStatus.UNPROCESSABLE_ENTITY, SourceApiSchema.Unreadable.CODE, false);
    } catch (DomainFailure waiting) {
      // The refusal of a credential that has been replaced says nothing about the one in force.
      if (!rejected.get() || waiting instanceof SourceApiRecovery.Replaced) throw waiting;
      var properties = new HashMap<>(waiting.properties());
      properties.put("reason", SourceApiFetchPort.Failure.CREDENTIAL_REJECTED);
      throw new DomainFailure(waiting.status(), waiting.code(), waiting.getMessage(), properties);
    }
  }

  private JsonNode decode(SourceApiFetchPort.Response response,boolean exact) throws java.io.IOException {
    var reader=json.reader();
    if (exact) reader=reader.with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    JsonNode body = reader
        .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
        .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(response.body());
    if (!(body instanceof com.fasterxml.jackson.databind.node.ObjectNode object))
      throw new SourceApiSchema.Unreadable();
    if (response.schemaVersion() != null && !response.schemaVersion().equals(SourceApiSchema.text(body, "schemaVersion")))
      throw new SourceApiSchema.Unreadable();
    if (response.epoch() != null) {
      if (body.has("epoch") && !response.epoch().equals(SourceApiSchema.text(body,"epoch"))) throw new SourceApiSchema.Unreadable();
      object.put("epoch",response.epoch());
    }
    return object;
  }

  private Map<String,Object> unitProfile(UUID profileId, int version, PrepareRequest request, SchemaRead read,
      Map<String,Object> extraction, SourceApiReadiness.Result readiness) {
    var columns = SourceApiSchema.columns(read.schema());
    var geometry = SourceApiSchema.geometryOf(read.schema());
    var parameters = SourceApiSchema.readParameters(read.schema(), extraction);
    var out = new LinkedHashMap<String,Object>();
    out.put("schema", "ouf.source-unit-profile.v1");
    out.put("view", "UNIT");
    out.put("profileMode", "SCHEMA_ONLY");
    out.put("sourceKind", "API");
    out.put("origin", Map.of("bindingRef", request.bindingRef(), "collection", request.collection()));
    out.put("profileId", profileId.toString());
    out.put("profileVersion", version);
    out.put("unitRef", SourceApiSchema.UNIT_REF);
    out.put("unitKind", "COLLECTION");
    out.put("unitName", read.entry().title());
    out.put("status", readiness.status());
    if (!readiness.ready()) out.put("rejection", Map.of("code", readiness.findings().stream()
        .filter(f -> f.severity().equals("ERROR")).findFirst().orElseThrow().code()));
    out.put("recordModel", "ONE_ITEM_ONE_SOURCE_OBJECT");
    out.put("schemaHash", hashes.of(SourceApiSchema.structure(columns, read.schema().key(), geometry, parameters)));
    out.put("columnsHash", hashes.of(columns));
    out.put("limitsProfile", "source-api-1024.v1");
    out.put("recordCount", null);
    out.put("columnCount", columns.size());
    out.put("keys", Map.of("declared", List.of(read.schema().key()), "candidates", List.of()));
    out.put("geometry", geometry);
    out.put("readParameters", parameters);
    out.put("columns", columns);
    return out;
  }

  private Map<String,Object> readinessView(SourceApiReadiness.Result readiness, PrepareRequest request, SchemaRead read,
      Map<String,Object> extraction, boolean boundElsewhere, boolean sourceIdTaken) {
    var out = new LinkedHashMap<String,Object>();
    out.put("status", readiness.status());
    out.put("recoveryWindow", readiness.recoveryWindow());
    out.put("findings", readiness.findings().stream().map(SourceApiReadiness.Finding::asMap).toList());
    if (readiness.ready()) return out;
    boolean adjustable = "EXTRACTION".equals(readiness.scope()) || readiness.findings().stream().anyMatch(f ->
        "ONB_API_DELETIONS_UNREACHABLE".equals(f.code()) || "ONB_API_BOOTSTRAP_INCOMPLETE".equals(f.code()));
    var corrected = adjustable ? SourceApiReadiness.correct(extraction, read.entry()) : null;
    // Offer only a correction the owner itself proves READY on the same snapshot; otherwise the cause is not the agent's.
    if (corrected != null && SourceApiReadiness.evaluate(read.entry(), read.schema(), corrected, boundElsewhere, sourceIdTaken, installation.guarantees(request.bindingRef())).ready()) {
      var arguments = new LinkedHashMap<String,Object>();
      arguments.put("bindingRef", request.bindingRef());
      arguments.put("collection", request.collection());
      arguments.put("sourceId", request.sourceId());
      arguments.put("name", request.name());
      arguments.put("owner", request.owner());
      arguments.put("extraction", corrected);
      out.put("rejectionScope", "EXTRACTION");
      out.put("correctedArguments", arguments);
      out.put("correctionCommandKey", UUID.randomUUID().toString());
    } else out.put("rejectionScope", "SOURCE");
    return out;
  }

  // ---------------------------------------------------------------- read

  public Map<String,Object> readCommand(String tenant, String subject, UUID commandKey) {
    requireActor(tenant, subject);
    // Observe admission and settlement at one database snapshot.
    var rows=db.sql("""
        select c.profile_id,i.error_code,i.error_status,i.error_properties::text
        from ouf_onboarding.api_prepare_intent i left join ouf_onboarding.api_prepare_command c
          using(tenant_id,subject_id,command_key)
        where i.tenant_id=:t and i.subject_id=:u and i.command_key=:k
        """).param("t",tenant).param("u",subject).param("k",commandKey).query().listOfRows();
    if (rows.isEmpty()) throw failure(HttpStatus.NOT_FOUND,"ONB_API_COMMAND_NOT_FOUND",false);
    var row=rows.getFirst();
    if (row.get("profile_id") instanceof UUID profile) return result(snapshot(profile).orElseThrow());
    if (row.get("error_code")!=null) throw retainedError(row);
    throw failure(HttpStatus.CONFLICT,"ONB_API_COMMAND_PENDING",false);
  }

  public Map<String,Object> readSource(String tenant, String subject, String sourceId) {
    requireActor(tenant, subject);
    if (sourceId == null || !sourceId.matches(SOURCE_ID)) throw new IllegalArgumentException("Invalid sourceId");
    var latest = db.sql("""
        select s.profile_id from ouf_onboarding.api_unit_registration r join ouf_onboarding.api_unit_snapshot s
          on s.tenant_id=r.tenant_id and s.binding_ref=r.binding_ref and s.collection=r.collection and s.source_id=r.source_id
        where r.source_id=:s and r.tenant_id=:t and r.registered_by=:u and s.prepared_by=:u order by s.profile_version desc limit 1
        """).param("s", sourceId).param("t", tenant).param("u", subject).query(UUID.class).optional()
        .orElseThrow(() -> failure(HttpStatus.NOT_FOUND, "ONB_API_SOURCE_NOT_FOUND", false));
    return result(visibleSnapshot(latest, tenant, subject));
  }

  /** {@code UNIT} view of an exact snapshot (§3): the pages of a profileId never change. */
  public Map<String,Object> readUnit(String tenant, String subject, UUID profileId, String unitRef, Integer offset, Integer limit) {
    requireActor(tenant, subject);
    var row = visibleSnapshot(profileId, tenant, subject);
    if (!SourceApiSchema.UNIT_REF.equals(unitRef)) throw failure(HttpStatus.NOT_FOUND, "ONB_PROFILE_UNIT_NOT_FOUND", false);
    @SuppressWarnings("unchecked") var unit = new LinkedHashMap<String,Object>((Map<String,Object>)row.get("unit_profile"));
    @SuppressWarnings("unchecked") var columns = (List<Map<String,Object>>)unit.remove("columns");
    int from = offset == null ? 0 : offset, size = limit == null ? ManagedFileLimits.COLUMN_PAGE_SIZE : limit;
    if (from < 0 || from > 1023 || from > 0 && from >= columns.size() || size < 1 || size > ManagedFileLimits.COLUMN_PAGE_SIZE)
      throw new DomainFailure(HttpStatus.BAD_REQUEST, "ONB_PROFILE_PAGE_INVALID", "Invalid unit page");
    if (!"READY".equals(unit.get("status")) && from!=0) throw failure(HttpStatus.BAD_REQUEST,"ONB_PROFILE_PAGE_INVALID",false);
    unit.put("offset",from);
    unit.put("workflowState", "UNIT");
    unit.put("reasonCode", "READY".equals(unit.get("status")) ? "SOURCE_API_UNIT_READY" : "SOURCE_API_UNIT_REJECTED");
    return paging.schemaOnly(unit,"READY".equals(unit.get("status")) ? columns : List.of(),from,size);
  }

  /** The owner checks of ouf.extraction-unit.v1 §7 for a {@code collection:} reference. */
  public Map<String,Object> verify(SourceUnitProfiles.Reference reference, String tenant, String subject) {
    var row = visibleSnapshot(reference.profileId(), tenant, subject);
    if (((Number)row.get("profile_version")).intValue() != reference.profileVersion())
      throw failure(HttpStatus.CONFLICT, "ONB_UNIT_PROFILE_CHANGED", false);
    if (!SourceApiSchema.UNIT_REF.equals(reference.unitRef())) throw failure(HttpStatus.NOT_FOUND, "ONB_PROFILE_UNIT_NOT_FOUND", false);
    @SuppressWarnings("unchecked") var unit = (Map<String,Object>)row.get("unit_profile");
    if (!"READY".equals(row.get("status")))
      throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY, "ONB_UNIT_REJECTED", "Unit was rejected", Map.of("rejection", unit.get("rejection")));
    if (!reference.schemaHash().equals(row.get("schema_hash"))) throw failure(HttpStatus.CONFLICT, "ONB_UNIT_SCHEMA_CHANGED", false);
    return row;
  }

  public String sourceOfProfile(String tenant,String subject,UUID profile) {
    return (String)visibleSnapshot(profile,tenant,subject).get("source_id");
  }

  private Map<String,Object> visibleSnapshot(UUID profileId, String tenant, String subject) {
    var row = snapshot(profileId).filter(s -> tenant.equals(s.get("tenant_id")) && subject.equals(s.get("prepared_by")));
    return row.orElseThrow(() -> failure(HttpStatus.NOT_FOUND, "ONB_FILE_PROFILE_NOT_FOUND", false));
  }

  Optional<Map<String,Object>> snapshot(UUID profileId) {
    return db.sql("""
        select profile_id,tenant_id,binding_ref,collection,source_id,profile_version,prepared_by,schema_version,fields_sha256,epoch,
          unit_profile::text unit_profile,schema_hash,extraction::text extraction,readiness::text readiness,status,
          source_schema::text source_schema
        from ouf_onboarding.api_unit_snapshot where profile_id=:p
        """).param("p", profileId).query().listOfRows().stream().findFirst().map(row -> {
          var out = new LinkedHashMap<String,Object>(row);
          for (String key : List.of("unit_profile","extraction","readiness","source_schema")) out.put(key, parse((String)row.get(key)));
          return out;
        });
  }

  private void checkIntent(Map<String,Object> scope,String hash) {
    var row=db.sql("select request_hash,error_code,error_status,error_properties::text,resumable from ouf_onboarding.api_prepare_intent where tenant_id=:t and subject_id=:u and command_key=:k")
        .params(scope).query().singleRow();
    if(!hash.equals(row.get("request_hash"))) throw failure(HttpStatus.CONFLICT,"ONB_COMMAND_KEY_CONFLICT",false);
    if(row.get("error_code")!=null && !Boolean.TRUE.equals(row.get("resumable"))) throw retainedError(row);
  }
  private DomainFailure retainedError(Map<String,Object> row) {
    String code=(String)row.get("error_code");
    return new DomainFailure(HttpStatus.valueOf((Integer)row.get("error_status")),code,code,parse((String)row.get("error_properties")));
  }
  public String sourceOfCommand(String tenant,String subject,UUID commandKey) {
    return db.sql("select source_id from ouf_onboarding.api_prepare_intent where tenant_id=:t and subject_id=:u and command_key=:k")
        .param("t",tenant).param("u",subject).param("k",commandKey).query(String.class).optional()
        .orElseThrow(()->failure(HttpStatus.NOT_FOUND,"ONB_API_COMMAND_NOT_FOUND",false));
  }

  private Optional<Map<String,Object>> command(String tenant, String subject, UUID key) {
    return db.sql("select request_hash,profile_id from ouf_onboarding.api_prepare_command where tenant_id=:t and subject_id=:u and command_key=:k")
        .param("t", tenant).param("u", subject).param("k", key).query().listOfRows().stream().findFirst();
  }

  private Map<String,Object> replay(Map<String,Object> prior, String requestHash) {
    if (!requestHash.equals(prior.get("request_hash"))) throw failure(HttpStatus.CONFLICT, "ONB_COMMAND_KEY_CONFLICT", false);
    var row=snapshot((UUID)prior.get("profile_id")).orElseThrow();
    if ("READY".equals(row.get("status")))
      columns.api((String)row.get("tenant_id"),(String)row.get("source_id"),(UUID)row.get("profile_id"));
    return result(row);
  }

  /** ouf.source-api-registration.v1 (§3.2), derived only from the immutable snapshot. */
  @SuppressWarnings("unchecked")
  Map<String,Object> result(Map<String,Object> row) {
    var unit = (Map<String,Object>)row.get("unit_profile");
    var readiness = (Map<String,Object>)row.get("readiness");
    var out = new LinkedHashMap<String,Object>();
    out.put("schema", "ouf.source-api-registration.v1");
    out.put("sourceId", row.get("source_id"));
    out.put("bindingRef", row.get("binding_ref"));
    out.put("collection", row.get("collection"));
    var ref = new LinkedHashMap<String,Object>();
    ref.put("profileId", row.get("profile_id").toString());
    ref.put("profileVersion", row.get("profile_version"));
    ref.put("unitRef", SourceApiSchema.UNIT_REF);
    ref.put("schemaHash", row.get("schema_hash"));
    out.put("unitProfileRef", ref);
    out.put("schemaVersion", row.get("schema_version"));
    out.put("fieldsSha256", row.get("fields_sha256"));
    out.put("epoch", row.get("epoch"));
    out.put("columnCount", unit.get("columnCount"));
    out.put("extraction", row.get("extraction"));
    out.put("readiness", readiness);
    boolean ready = "READY".equals(row.get("status"));
    if (ready) out.put("next",SourceApiNext.plan(ref,(List<?>)unit.get("columns")));
    out.put("workflowState", ready ? "READY" : "REJECTED");
    out.put("reasonCode", ready ? PREPARED_READY : "EXTRACTION".equals(readiness.get("rejectionScope")) ? REJECTED_EXTRACTION : REJECTED_SOURCE);
    return out;
  }

  // ---------------------------------------------------------------- helpers

  private void lock(String key) {
    db.sql("select pg_advisory_xact_lock(hashtextextended(:k,0))").param("k", key).query().singleRow();
  }

  private static void requireActor(String tenant, String subject) {
    if (tenant == null || tenant.isBlank() || tenant.length() > 256 || subject == null || subject.isBlank())
      throw new DomainFailure(HttpStatus.FORBIDDEN, "ONB_API_SCOPE_UNPROVEN", "Authenticated tenant and subject required");
  }

  private static void requireBinding(String bindingRef) {
    if (bindingRef == null || !bindingRef.matches(SourceApiSchema.BINDING_PATTERN)) throw new IllegalArgumentException("Invalid bindingRef");
  }

  static UUID canonicalUuid4(String key) {
    if (key == null) throw new IllegalArgumentException("UUIDv4 commandKey required");
    UUID id = UUID.fromString(key);
    if (!id.toString().equals(key) || id.version() != 4 || id.variant() != 2) throw new IllegalArgumentException("UUIDv4 commandKey required");
    return id;
  }

  static DomainFailure failure(HttpStatus status, String code, boolean retryable) {
    return new DomainFailure(status, code, code, Map.of("workflowState", "ERROR", "reasonCode", code, "retryable", retryable));
  }

  private static String digest(String value) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
    catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }

  private String write(Object value) {
    try { return json.writeValueAsString(value); } catch (JsonProcessingException e) { throw new IllegalStateException("ONB_API_SERIALIZATION", e); }
  }

  private Map<String,Object> parse(String value) {
    try { return json.readValue(value, new TypeReference<LinkedHashMap<String,Object>>() {}); }
    catch (JsonProcessingException e) { throw new IllegalStateException("ONB_API_SNAPSHOT_UNREADABLE", e); }
  }
}
