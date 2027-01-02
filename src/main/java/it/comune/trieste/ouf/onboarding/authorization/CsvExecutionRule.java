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
  @Value("${ouf.onboarding.open-data.enabled:false}") private boolean openData;
  private static final List<String> REMINDERS=List.of("ouf.ingestion.onboarding.quarantines.read","ouf.udp.lot.onboarding.quarantine.read");
  @Value("${ouf.onboarding.row-model.references-enabled:false}") private boolean references;
  private static final List<String> REFERENCES=List.of("ouf.udp.onboarding.references.preview",
      "ouf.udp.onboarding.references.write","ouf.semantic.reference-definition.read");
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

  private String secondIngestion="",secondUdp="";
  @Value("${ouf.onboarding.row-model.semantic-client:}") private String semantic="";
  @Value("${ouf.authorization.row-control.revocation-client:}") private String revoker="";

  @org.springframework.beans.factory.annotation.Autowired
  void overlap(@Value("${ouf.onboarding.row-model.ingestion-next-client:}") String secondIngestion,
               @Value("${ouf.onboarding.row-model.udp-next-client:}") String secondUdp) {
    this.secondIngestion=secondIngestion;
    this.secondUdp=secondUdp;
  }

  String configuredUdp() { return udp; }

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

  private static final List<String> INGESTION=List.of(READ,"ouf.onboarding.lot-candidate.read",FILE,
      "ouf.onboarding.mapping-evidence.read","ouf.onboarding.lot-outcome.write","ouf.onboarding.lot-grant.request",
      "ouf.onboarding.ingestion-decision.read","ouf.authorization.ingestion-decision.read");
  private static final List<String> UDP=List.of(READ,"ouf.onboarding.lot-candidate.read","ouf.onboarding.lot-run.read");

  @Override List<Grant> compile(String target,Instant start,Instant end) {
    return proposal(target,start,end,List.of());
  }

  private static final String INTERNET="ouf.udp.onboarding.open-data.write";

  private record Slot(MappingReader role,int number,String client) {}

  @Override List<Grant> proposal(String target,Instant start,Instant end,List<Grant> prior) {
    var slots=new ArrayList<Slot>();
    for(var role:MappingReader.values()) {
      boolean runtime=role==MappingReader.INGESTION_RUNTIME;
      String first=runtime?ingestion:udp,second=runtime?secondIngestion:secondUdp;
      var clients=second.isEmpty()?List.of(first):List.of(first,second);
      var free=new ArrayList<>(clients);
      var retained=new HashMap<Integer,String>();
      for(var grant:role.readers(prefix(target),prior))
        if(free.remove(grant.servicePrincipalId()))
          retained.put(grant.grantId().endsWith(":2")?2:1,grant.servicePrincipalId());
      for(int n=1;n<=2;n++) {
        if(retained.containsKey(n)) slots.add(new Slot(role,n,retained.get(n)));
        else if(!free.isEmpty()) slots.add(new Slot(role,n,free.removeFirst()));
      }
    }
    return compile(target,start,end,slots,openData,references);
  }

  // A running replica validates the approved slots, never its local rotation candidates.
  @Override boolean complete(String target,List<Grant> actual) {
    var slots=new ArrayList<Slot>();
    for(var role:MappingReader.values()) {
      var reads=role.readers(prefix(target),actual);
      if(reads.isEmpty() || reads.size()>2 || reads.stream().map(Grant::grantId).distinct().count()!=reads.size())
        return false;
      for(var grant:reads) slots.add(new Slot(role,grant.grantId().endsWith(":2")?2:1,grant.servicePrincipalId()));
    }
    var first=actual.getFirst();
    // Turning publication on or off must not stop the ordinary files until someone approves the rule again.
    boolean internet=actual.stream().anyMatch(g->INTERNET.equals(g.capabilityId()));
    var expected=compile(target,first.validFrom(),first.validUntil(),slots,internet,
        actual.stream().anyMatch(g->REFERENCES.contains(g.capabilityId())));
    // A prior approval remains valid for loads, without granting either new read.
    if(actual.stream().noneMatch(g->REMINDERS.contains(g.capabilityId())))
      expected=expected.stream().filter(g->!REMINDERS.contains(g.capabilityId())).toList();
    return actual.size()==expected.size() && new HashSet<>(actual).equals(new HashSet<>(expected));
  }

  private List<Grant> compile(String target,Instant start,Instant end,List<Slot> slots,boolean internet,boolean links) {
    if(!enabled || tenant.isBlank() || !tenant.equals(target)) throw new SecurityException();
    var routes=clients.getIfAvailable();
    if(routes==null) throw new SecurityException();
    String auth=routes.client(tenant,"AUTHORIZATION");
    if(!onboarding.equals(routes.client(tenant,"ONBOARDING")) || onboarding.isBlank() || auth==null
        || auth.isBlank() || onboarding.equals(auth)) throw new SecurityException();
    var ids=new HashSet<>(List.of(onboarding,auth,semantic,revoker));
    var grants=new ArrayList<Grant>();
    for(String cap:OUTBOUND) {
      boolean a=cap.contains(".authorization.");
      grants.add(member(prefix(tenant)+(a?"authorization":"onboarding")+":"+cap,a?auth:onboarding,cap,start,end));
    }
    for(String cap:REMINDERS) grants.add(member(prefix(tenant)+"onboarding:"+cap,onboarding,cap,start,end));
    for(var slot:slots) {
      String client=slot.client();
      if(client==null || client.isBlank() || client.contains(",") || !ids.add(client)
          || client.chars().anyMatch(c->Character.isWhitespace(c) || Character.isISOControl(c))) throw new SecurityException();
      for(String cap:slot.role()==MappingReader.UDP?UDP:INGESTION)
        grants.add(member(slot.role().grant(prefix(target),cap,slot.number()),client,cap,start,end));
    }
    // Last: the first grant is the template of the request, which must not depend on an optional function.
    if(internet) grants.add(member(prefix(tenant)+"onboarding:"+INTERNET,onboarding,INTERNET,start,end));
    if(links) for(String cap:REFERENCES) grants.add(member(prefix(tenant)+"onboarding:"+cap,onboarding,cap,start,end));
    return List.copyOf(grants);
  }

  private Grant member(String grantId,String client,String cap,Instant start,Instant end) {
    return new Grant(grantId,cap,tenant,null,client,null,start,end,
        new GrantConstraints("ALLOW",null,resource(tenant,"template",cap).resourceType(),null,attributes,null,null,null,null,null));
  }
}
