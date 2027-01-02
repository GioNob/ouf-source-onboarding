package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.AuthorizationPolicy.Grant;
import java.util.List;

/** Stable destination of a mapping decision, independent of the authenticated client. */
public enum MappingReader {
  INGESTION_RUNTIME("ingestion"), UDP("udp");

  final String key;
  MappingReader(String key) { this.key=key; }

  static MappingReader configured(String client,String ingestion,String udp) {
    if(client==null || client.isBlank() || client.equals(ingestion)==client.equals(udp)) throw new SecurityException();
    return client.equals(udp)?UDP:INGESTION_RUNTIME;
  }

  String grant(String prefix,String capability,int slot) {
    return prefix+key+":"+capability+(slot==2?":2":"");
  }

  static MappingReader ofGrant(String prefix,String grant) {
    for(var role:values()) for(int slot=1;slot<=2;slot++)
      if(role.grant(prefix,CsvExecutionRule.READ,slot).equals(grant)) return role;
    throw new SecurityException();
  }

  List<Grant> readers(String prefix,List<Grant> grants) {
    return grants.stream().filter(g->grant(prefix,CsvExecutionRule.READ,1).equals(g.grantId())
        || grant(prefix,CsvExecutionRule.READ,2).equals(g.grantId())).toList();
  }
}
