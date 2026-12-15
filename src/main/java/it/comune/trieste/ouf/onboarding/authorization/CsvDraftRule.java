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
final class CsvDraftRule extends CsvRule {
  static final String ID="csv-draft-v2";
  static final String ASSESS="ouf.semantic.row-model.assess";
  private static final Map<String,String> DRAFT=Map.of("sourceMode","CSV","sourceState","DRAFT");
  private final String onboarding,semantic,mcp;

  CsvDraftRule(@Value("${ouf.onboarding.row-model.enabled:false}") boolean row,
               @Value("${ouf.onboarding.row-model.v2-enabled:false}") boolean v2,
               @Value("${ouf.onboarding.row-model.workload-tenant:}") String tenant,
               @Value("${ouf.onboarding.row-model.workload-client:}") String onboarding,
               @Value("${ouf.onboarding.row-model.semantic-client:}") String semantic,
               @Value("${ouf.authorization.analysis-mandate.mcp-workload:}") String mcp) {
    super(ID,row && v2,tenant,DRAFT);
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
      if (g.grantId().startsWith(ID+":") || g.grantId().startsWith(CsvExecutionRule.ID+":") || ASSESS.equals(g.capabilityId()) && c!=null
          && "ALLOW".equals(c.effect()) && "semantic.row-model".equals(c.resourceType())
          && c.resourceAttributes().entrySet().containsAll(DRAFT.entrySet())) result.add(g);
    }
    return result;
  }
}
