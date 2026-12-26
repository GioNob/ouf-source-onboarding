package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import java.time.Instant;
import java.util.*;

abstract class CsvRule {
  final String id,tenant;
  final boolean enabled;
  final Map<String,String> attributes;

  CsvRule(String id,boolean enabled,String tenant,Map<String,String> attributes) {
    this.id=id;
    this.enabled=enabled;
    this.tenant=tenant;
    this.attributes=attributes;
  }

  abstract List<Grant> compile(String target,Instant start,Instant end);

  List<Grant> proposal(String target,Instant start,Instant end,List<Grant> prior) {
    return compile(target,start,end);
  }

  boolean complete(String target,List<Grant> actual) {
    var first=actual.getFirst();
    return new HashSet<>(actual).equals(new HashSet<>(compile(target,first.validFrom(),first.validUntil())));
  }

  final String prefix(String tenant) {
    return id+":"+UUID.nameUUIDFromBytes(tenant.getBytes(java.nio.charset.StandardCharsets.UTF_8))+":";
  }

  final List<Grant> members(String target,List<Grant> grants) {
    String prefix=prefix(target);
    return grants.stream().filter(g->g.grantId().startsWith(prefix)).toList();
  }

  // The request selects a fixed template. The caller cannot supply additional workloads or operations.
  void replace(String target,List<Grant> grants,Grant request) {
    if (!enabled || !tenant.equals(target) || tenant.isBlank()) throw new SecurityException();
    var prior=members(target,grants);
    if (prior.stream().anyMatch(g->!target.equals(g.tenantId()) || g.constraints()==null
        || !"ALLOW".equals(g.constraints().effect()) || !attributes.equals(g.constraints().resourceAttributes())))
      throw new SecurityException();
    if (request==null && prior.isEmpty()) throw new IllegalArgumentException("AUTH_GRANT_NOT_FOUND");
    List<Grant> next=List.of();
    if (request!=null) {
      next=proposal(target,request.validFrom(),request.validUntil(),prior);
      var template=next.getFirst();
      if (!request.equals(new Grant(id,template.capabilityId(),target,null,template.servicePrincipalId(),null,request.validFrom(),request.validUntil(),
          template.constraints()))) throw new IllegalArgumentException("AUTH_CSV_TEMPLATE_INVALID");
      if (new HashSet<>(prior).equals(new HashSet<>(next))) throw new IllegalArgumentException("AUTH_PROPOSAL_NO_CHANGE");
    }
    grants.removeAll(prior);
    grants.addAll(next);
  }

  List<Grant> view(String target,PolicyBundle policy) {
    return members(target,policy.grants());
  }

  PolicyBundle scoped(PolicyBundle active,String target) {
    var actual=view(target,active);
    boolean complete=!actual.isEmpty() && complete(target,actual);
    var selected=new ArrayList<Grant>();
    if (complete) selected.addAll(actual);
    for (var g:active.grants())
      if (g.constraints()!=null && "DENY".equals(g.constraints().effect())) selected.add(g);
    return new PolicyBundle(active.bundleId(),active.version(),active.publishedAt(),active.capabilities(),selected);
  }
}
