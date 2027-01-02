package it.comune.trieste.ouf.onboarding.application;

import java.time.OffsetDateTime;
import java.util.*;

public interface ProtectedLogStoreAdapter {
  /** Apply the exclusive key before LIMIT. Order by instant DESC, globally unique logRef ASC. */
  record Position(OffsetDateTime timestamp,String logRef) {}
  record Query(OffsetDateTime from,OffsetDateTime to,String service,String severity,String correlationId,String eventType,int limit,Position after){
    public Query(OffsetDateTime from,OffsetDateTime to,String service,String severity,String correlationId,String eventType,int limit) {
      this(from,to,service,severity,correlationId,eventType,limit,null);
    }
  }
  List<Map<String,Object>> search(Query query);
  Optional<Map<String,Object>> read(String logRef);
}
