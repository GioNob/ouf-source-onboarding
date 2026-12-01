package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Installation parameters only (D-056): without a Gateway URL the source API routes answer ONB_API_FETCH_UNCONFIGURED. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ouf.onboarding.source-api.gateway-base-url")
public class SourceApiTransport {
  @Bean SourceApiFetchPort sourceApiFetchPort(ObjectMapper json,
      @Value("${ouf.onboarding.source-api.gateway-base-url}") String base,
      @Value("${ouf.onboarding.source-api.fetch-path:/internal/sources/v1/fetch}") String path,
      @Value("${ouf.onboarding.source-api.token-file}") Path token,
      @Value("${ouf.onboarding.source-api.workload-tenant}") String workloadTenant,
      @Value("${ouf.onboarding.source-api.timeout:PT25S}") Duration timeout,
      @Value("${ouf.onboarding.source-api.max-response-bytes:5000000}") int maxBytes) {
    return new GatewaySourceApiClient(json, base, path, token, timeout, maxBytes) {
      @Override public void requireTenant(String tenant) {
        if (!tenant.equals(workloadTenant)) throw new Failure("SOURCE_ADMISSION_DENIED",null);
      }
    };
  }
}
