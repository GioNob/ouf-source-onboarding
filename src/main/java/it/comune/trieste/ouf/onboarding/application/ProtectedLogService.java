package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ProtectedLogService {
  public static final int MAX_RESULTS=200;private static final Duration MAX_WINDOW=Duration.ofDays(31);private static final Set<String> DIMENSIONS=Set.of("service","severity","eventType","actorType");
  public record Search(OffsetDateTime from,OffsetDateTime to,String service,String severity,String correlationId,String eventType,Integer limit,String cursor,String purpose){}
  public record Correlation(String key,String value,OffsetDateTime from,OffsetDateTime to,Integer limit,String purpose){}
  private final JdbcClient db;private final ObjectMapper json;private final CanonicalHash hashes;private final List<ProtectedLogStoreAdapter> stores;private final ProtectedLogAuthorizationGuard guard;private final ProtectedLogRedactionService redaction;private final TransactionTemplate tx;
  private final DistinctValuesCursors cursors;
  @org.springframework.beans.factory.annotation.Value("${ouf.protected-log.tenant-id:}") private String namespace="";
  public ProtectedLogService(JdbcClient db,ObjectMapper json,CanonicalHash hashes,List<ProtectedLogStoreAdapter> stores,ProtectedLogAuthorizationGuard guard,ProtectedLogRedactionService redaction,TransactionTemplate tx,DistinctValuesCursors cursors){this.cursors=cursors;this.db=db;this.json=json;this.hashes=hashes;this.stores=stores;this.guard=guard;this.redaction=redaction;this.tx=tx;}

  private List<?> cursorScope(OnboardingService.Actor actor,Search request) {
    return List.of("protected-log/search",namespace,actor.subject(),actor.type(),
        actor.capabilities().contains("ouf.ths.log.pii.read"),scope(request),request.purpose());
  }

  private ProtectedLogStoreAdapter.Position boundary(List<?> binding,String cursor) {
    if(cursor==null || cursor.isEmpty()) return null;
    try {
      return json.readValue(cursors.verifyKeyset(binding,cursor),ProtectedLogStoreAdapter.Position.class);
    } catch(IllegalArgumentException | java.io.IOException invalid) {
      throw invalid("THS_LOG_CURSOR_INVALID","Invalid pagination cursor");
    }
  }

  public Map<String,Object> search(Search request,OnboardingService.Actor actor,String auth,String correlation){
    authorize(actor,"ouf.ths.log.read",request.purpose(),auth,"SEARCH",scope(request),correlation);
    boolean personal=actor.capabilities().contains("ouf.ths.log.pii.read");
    var binding=cursorScope(actor,request);
    var page=run(request,personal,boundary(binding,request.cursor()));
    var rows=page.items();
    String next=page.more()?cursors.issueKeyset(binding,write(position(rows.getLast()))):"";
    audit(actor,"SEARCH",request.purpose(),scope(request),rows.size(),auth,"ALLOWED",correlation);
    return Map.of("items",rows,"resultCount",rows.size(),"nextCursor",next,"redacted",!personal,
        "partial",page.more(),"countLabel",page.countLabel());
  }
  public Map<String,Object> read(String logRef,String purpose,OnboardingService.Actor actor,String auth,String correlation){Map<String,Object> scope=Map.of("logRef",safe(logRef));authorize(actor,"ouf.ths.log.read.detail",purpose,auth,"READ",scope,correlation);Map<String,Object> found=stores.stream().map(s->s.read(logRef)).flatMap(Optional::stream).findFirst().orElseThrow(()->new DomainFailure(HttpStatus.NOT_FOUND,"THS_LOG_NOT_FOUND","Protected log event not found"));Map<String,Object> out=redaction.redact(found,actor.capabilities().contains("ouf.ths.log.pii.read"));audit(actor,"READ",purpose,scope,1,auth,"ALLOWED",correlation);return out;}
  public Map<String,Object> aggregate(Search request,String dimension,OnboardingService.Actor actor,String auth,String correlation){
    if(!DIMENSIONS.contains(dimension))throw invalid("THS_LOG_DIMENSION_INVALID","Unsupported aggregate dimension");
    Map<String,Object> scope=new LinkedHashMap<>(scope(request));
    int maximum=request.limit()==null?MAX_RESULTS:request.limit();
    scope.put("limit",maximum);
    scope.put("dimension",dimension);
    authorize(actor,"ouf.ths.log.aggregate",request.purpose(),auth,"AGGREGATE",scope,correlation);
    var page=run(new Search(request.from(),request.to(),request.service(),request.severity(),request.correlationId(),
        request.eventType(),maximum,null,request.purpose()),false,null);
    var counts=page.items().stream().collect(Collectors.groupingBy(r->String.valueOf(r.getOrDefault(dimension,"UNKNOWN")),
        TreeMap::new,Collectors.counting()));
    var buckets=counts.entrySet().stream().limit(100).map(e->Map.<String,Object>of("key",e.getKey(),"count",e.getValue(),
        "partial",page.more(),"countLabel",(page.more()?"almeno ":"")+e.getValue())).toList();
    audit(actor,"AGGREGATE",request.purpose(),scope,page.items().size(),auth,"ALLOWED",correlation);
    return Map.of("dimension",dimension,"buckets",buckets,"sourceCount",page.items().size(),
        "partial",page.more() || counts.size()>100,"countLabel",page.countLabel(),"bucketsTruncated",counts.size()>100);
  }
  public Map<String,Object> correlate(Correlation request,OnboardingService.Actor actor,String auth,String correlation){
    if(!"correlationId".equals(request.key()))
      throw invalid("THS_LOG_CORRELATION_KEY_INVALID","Only the predefined correlationId join is currently supported");
    Search search=new Search(request.from(),request.to(),null,null,request.value(),null,request.limit(),null,request.purpose());
    Map<String,Object> scope=Map.of("key","correlationId","value",safe(request.value()),
        "from",request.from().toString(),"to",request.to().toString());
    authorize(actor,"ouf.ths.log.correlate",request.purpose(),auth,"CORRELATE",scope,correlation);
    var page=run(search,actor.capabilities().contains("ouf.ths.log.pii.read"),null);
    audit(actor,"CORRELATE",request.purpose(),scope,page.items().size(),auth,"ALLOWED",correlation);
    return Map.of("correlationKey","correlationId","correlationValue",request.value(),"items",page.items(),
        "resultCount",page.items().size(),"partial",page.more(),"countLabel",page.countLabel());
  }

  public Map<String,Object> createExport(Search request,OnboardingService.Actor actor,String auth,String correlation){Map<String,Object> scope=scope(request);authorize(actor,"ouf.ths.log.export",request.purpose(),auth,"EXPORT_CREATE",scope,correlation);
    validate(request);
    var after=boundary(cursorScope(actor,request),request.cursor());
    if(after!=null) {
      // Verify at acceptance. The worker keeps the exact position even if the token expires while queued.
      scope.put("afterTime",after.timestamp().toString());
      scope.put("afterRef",after.logRef());
    }
    UUID id=UUID.randomUUID();db.sql("insert into ouf_onboarding.protected_log_export_job(export_id,requested_by,purpose,authorization_context_ref,request_scope) values(:i,:a,:p,:x,cast(:s as jsonb))").param("i",id).param("a",actor.subject()).param("p",request.purpose()).param("x",auth).param("s",write(scope)).update();audit(actor,"EXPORT_CREATE",request.purpose(),scope,0,auth,"ALLOWED",correlation);return export(id);}
  public Map<String,Object> export(UUID id,String purpose,OnboardingService.Actor actor,String auth,String correlation){authorize(actor,"ouf.ths.log.export.read",purpose,auth,"EXPORT_READ",Map.of("exportId",id),correlation);Map<String,Object> out=exportForActor(id,actor);audit(actor,"EXPORT_READ",purpose,Map.of("exportId",id),0,auth,"ALLOWED",correlation);return out;}
  public byte[] download(UUID id,String purpose,OnboardingService.Actor actor,String auth,String correlation){authorize(actor,"ouf.ths.log.download",purpose,auth,"DOWNLOAD",Map.of("exportId",id),correlation);Map<String,Object> row=rawExport(id);if(!actor.subject().equals(row.get("requested_by"))&&!actor.capabilities().contains("ouf.ths.log.download.any"))throw new DomainFailure(HttpStatus.FORBIDDEN,"THS_LOG_EXPORT_OWNER_REQUIRED","Export belongs to another operator");if(!"SUCCEEDED".equals(row.get("state"))||row.get("expires_at")==null||time(row.get("expires_at")).isBefore(OffsetDateTime.now(ZoneOffset.UTC)))throw new DomainFailure(HttpStatus.CONFLICT,"THS_LOG_EXPORT_NOT_READY","Export is not ready or has expired");byte[] bytes=String.valueOf(row.get("artifact")).getBytes(StandardCharsets.UTF_8);audit(actor,"DOWNLOAD",purpose,Map.of("exportId",id),((Number)row.get("record_count")).intValue(),auth,"ALLOWED",correlation);return bytes;}

  public Optional<Map<String,Object>> claimExport(String worker,Duration lease,Instant now){
    return tx.execute(status->db.sql("""
        with candidate as (
          select export_id from ouf_onboarding.protected_log_export_job
          where (state in ('READY','RETRY_WAIT') and next_attempt_at<=:n)
             or (state='RUNNING' and lease_until+make_interval(secs=>case
                   when created_at<=:n-interval '24 hours' then 900
                   when attempts=1 then 5 when attempts=2 then 15 when attempts=3 then 60
                   when attempts=4 then 300 else 900 end)<=:n)
          order by next_attempt_at,created_at for update skip locked limit 1
        )
        update ouf_onboarding.protected_log_export_job j
           set state='RUNNING',claimed_by=:w,lease_until=:u,attempts=attempts+1,updated_at=:n
         where export_id=(select export_id from candidate) returning j.*
        """).param("n",utc(now)).param("w",worker).param("u",utc(now.plus(lease))).query().listOfRows().stream().findFirst());
  }

  // The attempt fences late callbacks even when the new worker has the same name.
  private static final String OWNED_EXPORT="""
       where export_id=:i and state='RUNNING' and claimed_by=:w and attempts=:attempt
         and lease_until>clock_timestamp()
      """;

  public void completeExport(Map<String,Object> job,String worker,Duration retention){
    UUID id=(UUID)job.get("export_id");
    try {
      var scope=readMap(job.get("request_scope"));
      var after=scope.containsKey("afterTime")?new ProtectedLogStoreAdapter.Position(
          OffsetDateTime.parse(string(scope,"afterTime")),string(scope,"afterRef")):null;
      var page=run(fromScope(scope,String.valueOf(job.get("purpose"))),false,after);
      var rows=page.items();
      String artifact=write(Map.of("exportId",id,"generatedAt",OffsetDateTime.now(ZoneOffset.UTC).toString(),"items",rows,"partial",page.more(),"countLabel",page.countLabel()));
      String checksum=hashes.ofBytes(artifact.getBytes(StandardCharsets.UTF_8));
      db.sql("""
          update ouf_onboarding.protected_log_export_job
             set state='SUCCEEDED',claimed_by=null,lease_until=null,error_code=null,
                 record_count=:n,result_ref=:r,checksum=:h,artifact=cast(:a as jsonb),
                 expires_at=transaction_timestamp()+make_interval(secs=>:x),
                 completed_at=transaction_timestamp(),updated_at=transaction_timestamp()
          """+OWNED_EXPORT).param("n",rows.size()).param("r","protected-export://"+id).param("h",checksum)
          .param("a",artifact).param("x",retention.toSeconds()).param("i",id).param("w",worker)
          .param("attempt",job.get("attempts")).update();
    } catch(RuntimeException failure) {
      db.sql("""
          update ouf_onboarding.protected_log_export_job
             set state='RETRY_WAIT',claimed_by=null,lease_until=null,
                 next_attempt_at=transaction_timestamp()+make_interval(secs=>case
                   when created_at<=transaction_timestamp()-interval '24 hours' then 900
                   when attempts=1 then 5 when attempts=2 then 15 when attempts=3 then 60
                   when attempts=4 then 300 else 900 end),
                 error_code='THS_LOG_EXPORT_FAILED',updated_at=transaction_timestamp(),completed_at=null
          """+OWNED_EXPORT).param("i",id).param("w",worker).param("attempt",job.get("attempts")).update();
    }
  }

  private static ProtectedLogStoreAdapter.Position position(Map<String,Object> row) {
    return new ProtectedLogStoreAdapter.Position(time(row.get("timestamp")),Objects.requireNonNull((String)row.get("logRef")));
  }
  private PageWindow<Map<String,Object>> run(Search request,boolean personal,ProtectedLogStoreAdapter.Position after){
    validate(request);
    int wanted=limit(request)+1;
    var query=new ProtectedLogStoreAdapter.Query(request.from(),request.to(),blank(request.service()),
        blank(request.severity()),blank(request.correlationId()),blank(request.eventType()),wanted,after);
    var order=Comparator.comparing((ProtectedLogStoreAdapter.Position p)->p.timestamp().toInstant(),Comparator.reverseOrder())
        .thenComparing(ProtectedLogStoreAdapter.Position::logRef);
    var rows=stores.stream().flatMap(s->s.search(query).stream())
        .sorted(Comparator.comparing(ProtectedLogService::position,order)).limit(wanted)
        .map(row->redaction.redact(row,personal)).toList();
    // An adapter that ignored the boundary must not silently return the first page again.
    var previous=after;
    for(var row:rows) {
      var key=position(row);
      if(previous!=null && order.compare(previous,key)>=0) throw new IllegalStateException("THS_LOG_PAGE_INVALID");
      previous=key;
    }
    return PageWindow.of(rows,limit(request));
  }
  private void validate(Search r){if(r.from()==null||r.to()==null||!r.from().isBefore(r.to()))throw invalid("THS_LOG_INTERVAL_INVALID","A valid half-open time interval is required");if(Duration.between(r.from(),r.to()).compareTo(MAX_WINDOW)>0)throw invalid("THS_LOG_INTERVAL_TOO_LARGE","Log search interval cannot exceed 31 days");if(limit(r)<1||limit(r)>MAX_RESULTS)throw invalid("THS_LOG_RESULT_CAP_INVALID","Result limit must be between 1 and 200");}
  private void authorize(OnboardingService.Actor actor,String capability,String purpose,String auth,String op,Map<String,Object> scope,String correlation){try{guard.require(actor,capability,purpose,auth);}catch(DomainFailure failure){audit(actor,op,purpose==null?"unspecified":purpose,scope,0,auth==null?"unavailable":auth,"DENIED",correlation);throw failure;}}
  private void audit(OnboardingService.Actor actor,String op,String purpose,Map<String,Object> scope,int count,String auth,String outcome,String correlation){db.sql("insert into ouf_onboarding.protected_log_access_audit(access_id,actor_subject,operation,purpose,request_scope,result_count,authorization_context_ref,outcome,correlation_id) values(:i,:a,:o,:p,cast(:s as jsonb),:n,:x,:u,:c)").param("i",UUID.randomUUID()).param("a",actor.subject()).param("o",op).param("p",purpose).param("s",write(redaction.redact(scope,false))).param("n",count).param("x",auth).param("u",outcome).param("c",correlation).update();}
  private Map<String,Object> exportForActor(UUID id,OnboardingService.Actor actor){Map<String,Object> row=rawExport(id);if(!actor.subject().equals(row.get("requested_by"))&&!actor.capabilities().contains("ouf.ths.log.export.read.any"))throw new DomainFailure(HttpStatus.FORBIDDEN,"THS_LOG_EXPORT_OWNER_REQUIRED","Export belongs to another operator");Map<String,Object> out=new LinkedHashMap<>(row);out.remove("artifact");out.remove("authorization_context_ref");out.remove("request_scope");return out;}
  private Map<String,Object> export(UUID id){Map<String,Object> out=new LinkedHashMap<>(rawExport(id));out.remove("artifact");out.remove("authorization_context_ref");return out;}
  private Map<String,Object> rawExport(UUID id){Map<String,Object> row=db.sql("select export_id,requested_by,purpose,authorization_context_ref,request_scope::text request_scope,state,attempts,record_count,result_ref,checksum,artifact::text artifact,(artifact->>'partial')::boolean as partial,artifact->>'countLabel' as \"countLabel\",expires_at,error_code,created_at,updated_at,completed_at from ouf_onboarding.protected_log_export_job where export_id=:i").param("i",id).query().listOfRows().stream().findFirst().orElseThrow(()->new DomainFailure(HttpStatus.NOT_FOUND,"THS_LOG_EXPORT_NOT_FOUND","Protected log export not found"));Map<String,Object> out=new LinkedHashMap<>(row);if(out.get("request_scope")!=null)out.put("request_scope",readMap(out.get("request_scope")));return out;}
  private Map<String,Object> scope(Search r){Map<String,Object> out=new LinkedHashMap<>();out.put("from",Objects.toString(r.from(),null));out.put("to",Objects.toString(r.to(),null));put(out,"service",r.service());put(out,"severity",r.severity());put(out,"correlationId",r.correlationId());put(out,"eventType",r.eventType());out.put("limit",limit(r));return out;}
  private Search fromScope(Map<String,Object> s,String purpose){return new Search(OffsetDateTime.parse(String.valueOf(s.get("from"))),OffsetDateTime.parse(String.valueOf(s.get("to"))),string(s,"service"),string(s,"severity"),string(s,"correlationId"),string(s,"eventType"),((Number)s.getOrDefault("limit",MAX_RESULTS)).intValue(),null,purpose);}
  private Map<String,Object> readMap(Object value){try{return json.readValue(String.valueOf(value),new TypeReference<>(){});}catch(Exception e){throw new IllegalStateException("invalid persisted JSON",e);}}
  private String write(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalArgumentException(e);}}
  private static void put(Map<String,Object> map,String key,String value){if(value!=null&&!value.isBlank())map.put(key,value);}
  private static String string(Map<String,Object> map,String key){Object value=map.get(key);return value==null?null:String.valueOf(value);}
  private static String blank(String value){return value==null||value.isBlank()?null:value;}
  private static String safe(String value){return value==null?"":value.length()>500?value.substring(0,500):value;}
  private static int limit(Search r){return r.limit()==null?50:r.limit();}
  private static OffsetDateTime utc(Instant value){return OffsetDateTime.ofInstant(value,ZoneOffset.UTC);}
  private static OffsetDateTime time(Object value){if(value instanceof OffsetDateTime t)return t;if(value instanceof java.sql.Timestamp t)return t.toInstant().atOffset(ZoneOffset.UTC);return OffsetDateTime.parse(String.valueOf(value));}
  private static DomainFailure invalid(String code,String message){return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,code,message);}
}
