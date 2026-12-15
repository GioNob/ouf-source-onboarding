package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.application.RowCsvPractice;
import it.comune.trieste.ouf.onboarding.application.RowModelService;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** A single THS change, compiled into the existing per-capability bundle format. */
@Component
final class CsvDraftRule {
  static final String ID="csv-draft-v2";
  static final String ASSESS="ouf.semantic.row-model.assess";
  private static final Map<String,String> DRAFT=Map.of("sourceMode","CSV","sourceState","DRAFT");
  private final boolean enabled;
  private final String tenant,onboarding,semantic,mcp;

  CsvDraftRule(@Value("${ouf.onboarding.row-model.enabled:false}") boolean row,
               @Value("${ouf.onboarding.row-model.v2-enabled:false}") boolean v2,
               @Value("${ouf.onboarding.row-model.workload-tenant:}") String tenant,
               @Value("${ouf.onboarding.row-model.workload-client:}") String onboarding,
               @Value("${ouf.onboarding.row-model.semantic-client:}") String semantic,
               @Value("${ouf.authorization.analysis-mandate.mcp-workload:}") String mcp) {
    this.enabled=row && v2;
    this.tenant=tenant;
    this.onboarding=onboarding;
    this.semantic=semantic;
    this.mcp=mcp;
  }

  static ResourceContext resource(String tenant,String source,String capability) {
    if (source==null || source.isBlank()) throw new SecurityException();
    boolean semantic=ASSESS.equals(capability);
    return new ResourceContext(semantic?"semantic.row-model":"source",source,tenant,null,
        Map.of("module",semantic?"SEMANTIC":"ONBOARDING","sourceRef",source,"sourceMode","CSV","sourceState","DRAFT"));
  }

  private String prefix(String tenant) {
    return ID+":"+UUID.nameUUIDFromBytes(tenant.getBytes(java.nio.charset.StandardCharsets.UTF_8))+":";
  }

  private Grant grant(String name,String capability,String client,Instant start,Instant end) {
    return new Grant(prefix(tenant)+name,capability,tenant,null,client,null,start,end,
        new GrantConstraints("ALLOW",null,ASSESS.equals(capability)?"semantic.row-model":"source",
            null,DRAFT,null,null,null,null,null));
  }

  List<Grant> compile(String target,Instant start,Instant end) {
    var clients=List.of(onboarding,semantic,mcp);
    if (!enabled || tenant.isBlank() || !tenant.equals(target) || clients.stream().anyMatch(String::isBlank)
        || new HashSet<>(clients).size()!=3) throw new SecurityException();
    return List.of(grant("assess",ASSESS,onboarding,start,end),
        grant("pin",RowCsvPractice.PIN,semantic,start,end),
        grant("owner",RowCsvPractice.PIN,mcp,start,end),
        grant("evidence",RowCsvPractice.EVIDENCE,semantic,start,end),
        grant("attest",RowModelService.ATTEST,semantic,start,end));
  }

  private List<Grant> members(String target,List<Grant> grants) {
    String prefix=prefix(target);
    return grants.stream().filter(g->g.grantId().startsWith(prefix)).toList();
  }

  // The request selects a fixed template. The caller cannot supply additional workloads or operations.
  void replace(String target,List<Grant> grants,Grant request) {
    if (!enabled || !tenant.equals(target) || tenant.isBlank()) throw new SecurityException();
    var prior=members(target,grants);
    if (prior.stream().anyMatch(g->!target.equals(g.tenantId()) || g.constraints()==null
        || !"ALLOW".equals(g.constraints().effect()) || !DRAFT.equals(g.constraints().resourceAttributes())))
      throw new SecurityException();
    if (request==null && prior.isEmpty()) throw new IllegalArgumentException("AUTH_GRANT_NOT_FOUND");
    List<Grant> next=List.of();
    if (request!=null) {
      next=compile(target,request.validFrom(),request.validUntil());
      var template=next.getFirst();
      if (!request.equals(new Grant(ID,ASSESS,target,null,onboarding,null,request.validFrom(),request.validUntil(),
          template.constraints()))) throw new IllegalArgumentException("AUTH_CSV_TEMPLATE_INVALID");
      if (new HashSet<>(prior).equals(new HashSet<>(next))) throw new IllegalArgumentException("AUTH_PROPOSAL_NO_CHANGE");
    }
    grants.removeAll(prior);
    grants.addAll(next);
  }

  List<Grant> view(String target,PolicyBundle policy) {
    return members(target,policy.grants());
  }

  // Protect the logical rule on ordinary admin publication too. An alternate ID
  // with the same Semantic constraints would also be usable by the remote evaluator.
  static void preserve(PolicyBundle previous,PolicyBundle proposed) {
    if (!managed(previous).equals(managed(proposed))) throw new SecurityException("AUTH_CSV_CONFIRMATION_REQUIRED");
  }

  private static Set<Grant> managed(PolicyBundle policy) {
    if (policy==null) return Set.of();
    var result=new HashSet<Grant>();
    for (var g:policy.grants()) {
      var c=g.constraints();
      if (g.grantId().startsWith(ID+":") || ASSESS.equals(g.capabilityId()) && c!=null
          && "ALLOW".equals(c.effect()) && "semantic.row-model".equals(c.resourceType())
          && c.resourceAttributes().entrySet().containsAll(DRAFT.entrySet())) result.add(g);
    }
    return result;
  }

  PolicyBundle scoped(PolicyBundle active,String target) {
    var actual=view(target,active);
    boolean complete=false;
    if (!actual.isEmpty()) {
      var first=actual.getFirst();
      complete=new HashSet<>(actual).equals(new HashSet<>(compile(target,first.validFrom(),first.validUntil())));
    }
    var selected=new ArrayList<Grant>();
    if (complete) selected.addAll(actual);
    for (var g:active.grants())
      if (g.constraints()!=null && "DENY".equals(g.constraints().effect())) selected.add(g);
    return new PolicyBundle(active.bundleId(),active.version(),active.publishedAt(),active.capabilities(),selected);
  }
}
