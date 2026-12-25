package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Closed template. No client, operation or source supplied by the proposer. */
@Component
public final class CsvExecutionRule extends CsvRule {
  static final String ID="csv-execution-v2";
  static final String READ="ouf.onboarding.configuration.read";
  static final String FILE="ouf.object-storage.content.read";
  public interface Clients { String client(String tenant,String producer); }
  private final String onboarding,ingestion,udp;
  private final ObjectProvider<Clients> clients;
  private static final List<String> OUTBOUND=List.of(
      "ouf.ingestion.lot-preflight.write",
      "ouf.ingestion.mapping.check",
      "ouf.ingestion.onboarding.decisions.write",
      "ouf.ingestion.onboarding.withdrawals.write",
      "ouf.udp.mapping.check",
      "ouf.udp.onboarding.decisions.write",
      "ouf.udp.onboarding.withdrawals.write",
      "ouf.udp.onboarding.visibility.write",
      "ouf.udp.lot.onboarding.install",
      "ouf.udp.lot.onboarding.installed.read",
      "ouf.udp.lot.onboarding.head.read",
      "ouf.ingestion.authorization.decisions.write",
      "ouf.udp.authorization.decisions.write",
      "ouf.udp.lot.authorization.installed.read",
      "ouf.udp.lot.authorization.head.read");

  CsvExecutionRule(@Value("${ouf.onboarding.row-model.enabled:false}") boolean row,
      @Value("${ouf.onboarding.row-model.v2-enabled:false}") boolean v2,
      @Value("${ouf.onboarding.row-model.workload-tenant:}") String tenant,
      @Value("${ouf.onboarding.row-model.workload-client:}") String onboarding,
      @Value("${ouf.onboarding.row-model.ingestion-client:}") String ingestion,
      @Value("${ouf.onboarding.row-model.udp-client:}") String udp,ObjectProvider<Clients> clients) {
    super(ID,row && v2,tenant,Map.of("sourceMode","CSV","sourceState","APPROVED"));
    this.onboarding=onboarding;
    this.ingestion=ingestion;
    this.udp=udp;
    this.clients=clients;
  }

  static String scope(String capability) {
    return FILE.equals(capability)?"ouf.internal.object-storage.read":capability;
  }

  static ResourceContext resource(String tenant,String source,String capability) {
    if(source==null || source.isBlank()) throw new SecurityException();
    String type=switch(capability) {
      case READ,"ouf.onboarding.mapping-evidence.read","ouf.onboarding.lot-outcome.write" -> "published-configuration";
      default -> "source";
    };
    return new ResourceContext(type,source,tenant,null,Map.of("module","ONBOARDING","sourceRef",source,
        "sourceMode","CSV","sourceState","APPROVED"));
  }

  @Override List<Grant> compile(String target,Instant start,Instant end) {
    if(!enabled || tenant.isBlank() || !tenant.equals(target)) throw new SecurityException();
    var routes=clients.getIfAvailable();
    if(routes==null) throw new SecurityException();
    String auth=routes.client(tenant,"AUTHORIZATION");
    var ids=List.of(onboarding,auth,ingestion,udp);
    if(!onboarding.equals(routes.client(tenant,"ONBOARDING")) || ids.stream().anyMatch(String::isBlank)
        || new HashSet<>(ids).size()!=4) throw new SecurityException();
    var grants=new ArrayList<Grant>();
    for(String cap:OUTBOUND) {
      boolean a=cap.contains(".authorization.");
      grants.add(member(a?"authorization":"onboarding",a?auth:onboarding,cap,start,end));
    }
    for(String cap:List.of(READ,"ouf.onboarding.lot-candidate.read")) {
      grants.add(member("ingestion",ingestion,cap,start,end));
      grants.add(member("udp",udp,cap,start,end));
    }
    grants.add(member("udp",udp,"ouf.onboarding.lot-run.read",start,end));
    for(String cap:List.of(FILE,"ouf.onboarding.mapping-evidence.read","ouf.onboarding.lot-outcome.write",
        "ouf.onboarding.lot-grant.request","ouf.onboarding.ingestion-decision.read","ouf.authorization.ingestion-decision.read"))
      grants.add(member("ingestion",ingestion,cap,start,end));
    return List.copyOf(grants);
  }

  private Grant member(String role,String client,String cap,Instant start,Instant end) {
    return new Grant(prefix(tenant)+role+":"+cap,cap,tenant,null,client,null,start,end,
        new GrantConstraints("ALLOW",null,resource(tenant,"template",cap).resourceType(),null,attributes,null,null,null,null,null));
  }
}
