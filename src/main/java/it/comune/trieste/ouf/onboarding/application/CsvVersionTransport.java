package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** The comparison with UDP through the private Gateway. Without route, permission or token it waits. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-model.csv-version-enabled",havingValue="true")
final class CsvVersionTransport implements CsvComparisons.Udp {
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(CsvVersionTransport.class);
  private final ObjectProvider<RowControlGateway> gateway;

  CsvVersionTransport(ObjectProvider<RowControlGateway> gateway) { this.gateway=gateway; }

  @Override public JsonNode exchange(JsonNode opening,String operation,JsonNode request) {
    var channel=gateway.getIfAvailable();
    if(channel==null) throw waiting();
    try {
      return channel.version(opening.required("tenant").asText(),opening.required("sourceId").asText(),operation,(ObjectNode)request);
    } catch(SecurityException denied) {
      // Of this call: the owner says CSV_AUTHORITY when it is the practice that has no right.
      throw waiting();
    } catch(IllegalArgumentException | IllegalStateException | org.springframework.security.oauth2.jwt.JwtException unverified) {
      // Token, TLS or an unusable reply. Only our own codes are written.
      String code=String.valueOf(unverified.getMessage());
      LOG.warn("CSV_VERSION_UNVERIFIED operation={} cause={} code={}",operation,unverified.getClass().getSimpleName(),
          code.matches("[A-Z][A-Z0-9_]{2,60}")?code:"-");
      throw waiting();
    }
  }

  private static CsvComparisons.Wait waiting() { return new CsvComparisons.Wait("SERVICE_UNAVAILABLE",Duration.ZERO); }
}
