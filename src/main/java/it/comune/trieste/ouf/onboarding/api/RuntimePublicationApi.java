package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.RuntimePublicationEnvelope;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Read-only publication feed. Scheduling remains in Ingestion. */
@RestController
@RequestMapping("/api/onboarding/v1/runtime/publications")
public class RuntimePublicationApi {
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private it.comune.trieste.ouf.onboarding.application.RowExchange rowExchange;
  @org.springframework.beans.factory.annotation.Autowired private CsvBinding binding;
  @org.springframework.beans.factory.annotation.Autowired private it.comune.trieste.ouf.onboarding.application.CsvExecutionAccess access;
  private static final String READ="ouf.onboarding.configuration.read";
  private static final String ACTIVE="""
      select p.publication_id,p.source_id,p.onboarding_version_id,p.bundle_version,p.checksum,
             p.bundle::text bundle,s.status source_status,b.bundle_ref mapping_ref,b.tenant_id mapping_tenant,
             exists(select from ouf_onboarding.row_mapping_withdrawal_outbox w
                    where w.tenant_id=b.tenant_id and w.source_id=p.source_id and w.scope=b.bundle_ref
                      and w.version=p.onboarding_version_id) withdrawn
      from ouf_onboarding.published_configuration p join ouf_onboarding.source s using(source_id)
      left join ouf_onboarding.row_mapping_bundle b on b.publication_id=p.publication_id
      where p.active=true and
      """;
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RuntimePublicationApi.class);
  private final JdbcClient db;private final RuntimePublicationEnvelope envelopes;private final String tenant;
  public RuntimePublicationApi(JdbcClient db,RuntimePublicationEnvelope envelopes){this.db=db;this.envelopes=envelopes;this.tenant=envelopes.tenant();}
  @GetMapping(produces=MediaType.APPLICATION_JSON_VALUE) public byte[] page(@RequestParam(defaultValue="") String after,@RequestParam(defaultValue="20") int limit,HttpServletRequest request){
    if(request.getHeader(CsvBinding.HEADER)!=null) throw denied();
    OwnerAuthorization owner=authorize(request,null);if(limit<1||limit>20||after.length()>160)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"ONB_PUBLICATION_PAGE_INVALID");
    var items=new ArrayList<Map<String,Object>>();
    // Never return a denied source as the cursor. Skip wholly inaccessible batches internally.
    while(true) {
      var rows=db.sql(ACTIVE+"not exists(select from ouf_onboarding.csv_practice c where c.source_id=p.source_id) and p.source_id>:after order by p.source_id limit :limit").param("after",after).param("limit",limit).query().listOfRows();
      for(var row:rows) {
        try { require(owner,String.valueOf(row.get("source_id")));items.add(envelope(row,owner)); }
        catch(ResponseStatusException | IllegalArgumentException refused) {
          LOG.warn("ONB_PUBLICATION_LEFT_OUT source={} cause={}",row.get("source_id"),refused.getClass().getSimpleName());
        }
      }
      if(rows.size()<limit) return envelopes.encodePage(items,"");
      if(!items.isEmpty()) return envelopes.encodePage(items,(String)items.getLast().get("sourceId"));
      after=(String)rows.getLast().get("source_id");
    }
  }
  @GetMapping(value="/{sourceId}/active",produces=MediaType.APPLICATION_JSON_VALUE) public byte[] active(@PathVariable String sourceId,HttpServletRequest request){
    var owner=bound(request,sourceId,null);
    var row=db.sql(ACTIVE+"p.source_id=:source").param("source",sourceId).query().listOfRows().stream()
        .findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"ONB_ACTIVE_PUBLICATION_NOT_FOUND"));
    return envelopes.encode(envelope(row,owner));
  }
  @GetMapping(value="/resolve",produces=MediaType.APPLICATION_JSON_VALUE) public byte[] resolve(@RequestParam(required=false) String bundleRef,HttpServletRequest request){
    if(!CsvBinding.singleParameter(request,"bundleRef",bundleRef)) throw denied();
    if(bundleRef.length()>2048)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"ONB_PUBLICATION_REF_INVALID");
    var owner=bound(request,null,bundleRef);
    var rows=db.sql("select p.publication_id,p.source_id,p.onboarding_version_id,p.bundle_version,p.checksum,p.bundle::text bundle,s.status source_status,(select b.bundle_ref from ouf_onboarding.row_mapping_bundle b where b.publication_id=p.publication_id) mapping_ref from ouf_onboarding.published_configuration p join ouf_onboarding.source s using(source_id) where (p.bundle->>'bundleId')||':'||(p.bundle->>'bundleVersion')||':'||p.checksum=:ref limit 2").param("ref",bundleRef).query().listOfRows();
    if(rows.size()!=1)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"ONB_EXACT_PUBLICATION_NOT_FOUND");
    if(!access.practice((String)rows.getFirst().get("source_id"))) require(owner,String.valueOf(rows.getFirst().get("source_id")));
    return envelopes.encode(envelope(rows.getFirst(),owner));
  }
  private static ResponseStatusException denied() {
    return new ResponseStatusException(HttpStatus.FORBIDDEN,"ONB_RUNTIME_PUBLICATION_DENIED");
  }

  private OwnerAuthorization bound(HttpServletRequest request,String source,String ref) {
    try {
      boolean csv=request.getHeader(CsvBinding.HEADER)!=null;
      var authorized=!csv && source!=null?authorize(request,source):null;
      if(csv) {
        binding.csv(request,READ);
        if(request.getHeader("Idempotency-Key")!=null || ref==null &&
            (request.getQueryString()!=null || !request.getParameterMap().isEmpty())) throw denied();
      }
      var rows=db.sql("""
          select p.source_id,b.bundle_ref from ouf_onboarding.published_configuration p
          left join ouf_onboarding.row_mapping_bundle b on b.publication_id=p.publication_id
          where
          """+(source!=null?"p.active and p.source_id=:value":
          "(p.bundle->>'bundleId')||':'||(p.bundle->>'bundleVersion')||':'||p.checksum=:value")+" limit 2")
          .param("value",source!=null?source:ref).query().listOfRows();
      if(rows.size()>1) throw denied();
      if(rows.isEmpty() || rows.getFirst().get("bundle_ref")==null) {
        if(csv || !rows.isEmpty() && access.practice((String)rows.getFirst().get("source_id")))
          throw denied();
        return authorized!=null?authorized:authorize(request,source);
      }
      String resolved=(String)rows.getFirst().get("source_id");
      String mapped=(String)rows.getFirst().get("bundle_ref");
      String claim=csv?null:binding.source(request,READ);
      if(ref!=null && !ref.equals(mapped)) throw denied();
      if(claim!=null) {
        if(!claim.equals(resolved) || access.practice(resolved)) throw denied();
        return authorized!=null?authorized:authorize(request,source);
      }
      var owner=OwnerAuthorization.bind(request);
      access.publication(owner.principal(),resolved,mapped,READ);
      return owner;
    } catch(SecurityException denied) { throw new CsvDatabaseResolver.Denied("ONB_RUNTIME_PUBLICATION_DENIED",denied); }
  }

  private OwnerAuthorization authorize(HttpServletRequest request,String source){try{var owner=OwnerAuthorization.bind(request);if(tenant.isBlank()||owner.principal().actorType()!=PrincipalContext.ActorType.SERVICE)throw new SecurityException("ONB_RUNTIME_SERVICE_REQUIRED");require(owner,source);return owner;}catch(SecurityException e){throw new ResponseStatusException(HttpStatus.FORBIDDEN,"ONB_RUNTIME_PUBLICATION_DENIED");}}
  private void require(OwnerAuthorization owner,String source){try{owner.require("ouf.onboarding.configuration.read",new ResourceContext("published-configuration",source,tenant,null,source==null?Map.of("module","ONBOARDING"):Map.of("module","ONBOARDING","sourceRef",source)));}catch(SecurityException e){throw new ResponseStatusException(HttpStatus.FORBIDDEN,"ONB_RUNTIME_PUBLICATION_DENIED");}}
  private Map<String,Object> envelope(Map<String,Object> row,OwnerAuthorization owner){
    Object status=row.get("source_status");
    if(row.get("mapping_ref") instanceof String ref){
      if(rowExchange==null)throw new ResponseStatusException(HttpStatus.FORBIDDEN,"ROW_CONTRACT");
      try {
        // Only active and discovery carry this evidence. Exact mapping reads still require resolve.
        if(row.containsKey("withdrawn") && ("DISABLED".equals(status) || Boolean.TRUE.equals(row.get("withdrawn")))) {
          if(!tenant.equals(row.get("mapping_tenant"))) throw denied();
          rowExchange.authorizeWithdrawal(owner.principal(),(String)row.get("source_id"));
          status="DISABLED";
        } else rowExchange.resolve(owner.principal(),ref);
      }
      catch(SecurityException denied){throw new CsvDatabaseResolver.Denied("ROW_DENIED",denied);}
    }
    var receipt = db.sql("""
        select c.receipt_id,c.collection,c.publication_ref,p.tenant_id
        from ouf_onboarding.api_conversation_cadence c join ouf_onboarding.api_conversation p using(practice_id)
        where c.publication_id=:id and c.decision='CONFIRMED' and p.tenant_id=:tenant
        """).param("id",row.get("publication_id")).param("tenant",tenant).query().listOfRows().stream().findFirst();
    var proof = receipt.<Map<String,Object>>map(r -> Map.of("receiptId",r.get("receipt_id"),"collection",r.get("collection"),
        "publicationRef",r.get("publication_ref"),"tenantId",r.get("tenant_id"))).orElse(Map.of());
    return envelopes.body(row.get("publication_id"),(String)row.get("source_id"),row.get("onboarding_version_id"),
        row.get("bundle_version"),row.get("checksum"),status,(String)row.get("bundle"),proof);
  }
}
