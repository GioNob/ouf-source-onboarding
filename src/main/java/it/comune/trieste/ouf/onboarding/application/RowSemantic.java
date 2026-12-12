package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Only configured Gateway routes. No endpoint or credential from a model or a caller. */
@Component
@ConditionalOnProperty(name="ouf.onboarding.row-model.enabled", havingValue="true")
class RowSemantic {
  static final String READ = "ouf.semantic.row-model.read";
  static final String ASSESS = "ouf.semantic.row-model.assess";
  @Value("${ouf.onboarding.row-model.codelist-url:}")
  private String codelistUrl;
  private final SourceApiRecovery recovery;
  private final String catalogUrl, assessUrl, tokenFile, workloadTenant;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
      .followRedirects(HttpClient.Redirect.NEVER).build();

  RowSemantic(SourceApiRecovery recovery,
      @Value("${ouf.onboarding.row-model.catalog-url:}") String catalogUrl,
      @Value("${ouf.onboarding.row-model.assess-url:}") String assessUrl,
      @Value("${ouf.onboarding.row-model.token-file:}") String tokenFile,
      @Value("${ouf.onboarding.row-model.workload-tenant:}") String workloadTenant) {
    this.workloadTenant=workloadTenant;
    this.recovery = recovery;
    this.catalogUrl = catalogUrl;
    this.assessUrl = assessUrl;
    this.tokenFile = tokenFile;
  }

  record Release(JsonNode catalog, JsonNode generation) {
    Release {
      RowSchema.definition("catalog",catalog);
      require(generation.isIntegralNumber() && generation.longValue()>0
          || generation.isTextual() && !generation.asText().isBlank() && generation.asText().length()<=256,
          "ROW_GENERATION");
    }
    boolean matches(ObjectNode material) {
      return catalog.equals(material.get("catalog")) && generation.equals(material.get("generation"));
    }
  }

  Release catalog(String tenant) {
    var response = exchange(tenant,READ,catalogUrl,null);
    return new Release(response.path("catalog"),response.path("generation"));
  }

  ObjectNode assess(String tenant, ObjectNode request) {
    // Assessment itself is not evidence. Only the authenticated callback can change the archive.
    return exchange(tenant,ASSESS,assessUrl,request);
  }

  ObjectNode codelist(String tenant,ObjectNode request) {
    if (codelistUrl.isBlank() || codelistUrl.equals(assessUrl) || codelistUrl.equals(catalogUrl)) throw unavailable();
    return exchange(tenant,ASSESS,codelistUrl,request);
  }

  private ObjectNode exchange(String tenant,String capability,String url,ObjectNode body) {
    if (workloadTenant.isBlank() || !workloadTenant.equals(tenant)) throw new SecurityException();
    var destination = URI.create(url);
    if (!"https".equals(destination.getScheme()) || destination.getHost()==null || destination.getUserInfo()!=null
        || destination.getRawQuery()!=null || destination.getFragment()!=null || tokenFile.isBlank()
        || catalogUrl.equals(assessUrl)) throw unavailable();
    String token;
    try (var stream = Files.newInputStream(Path.of(tokenFile))) {
      byte[] bytes = stream.readNBytes(16385);
      if (bytes.length>16384) throw unavailable();
      token = new String(bytes,java.nio.charset.StandardCharsets.US_ASCII).strip();
      if (!token.matches("[A-Za-z0-9._~+/-]+=*")) throw unavailable();
    } catch (IOException e) { throw unavailable(); }
    var builder = HttpRequest.newBuilder(destination).timeout(Duration.ofSeconds(25))
        .header("Accept","application/json").header("Authorization","Bearer "+token);
    // Semantic /catalog: POST privato a corpo vuoto (sprint-05 review-08).
    if (body==null) builder.POST(HttpRequest.BodyPublishers.noBody());
    else builder.header("Content-Type","application/json").header("Idempotency-Key",hash(body))
        .POST(HttpRequest.BodyPublishers.ofString(canonical(body)));
    var request = builder.build();
    try {
      return recovery.fetch(tenant,"row-model:semantic",url.equals(codelistUrl)?capability+"/codelist":capability,() -> send(request));
    } catch (SourceApiFetchPort.Failure invalid) { throw unavailable(); }
  }

  private ObjectNode send(HttpRequest request) {
    try {
      var response = http.send(request,HttpResponse.BodyHandlers.ofInputStream());
      try (var in = response.body()) {
        int status = response.statusCode();
        if (Set.of(408,429,502,503,504).contains(status)) {
          int after;
          try { after=ManagedActivationCoordinator.retryAfter(response.headers().firstValue("Retry-After").orElse("")); }
          catch (it.comune.trieste.ouf.onboarding.domain.DomainFailure malformed) { throw invalid(); }
          throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",Duration.ofSeconds(Math.max(0,after)));
        }
        if (status<200 || status>=300) throw invalid();
        // Closing the stream also bounds a stalled body, beyond the JDK header timeout.
        var timer = java.util.concurrent.CompletableFuture.runAsync(() -> {
          try { in.close(); } catch (IOException ignored) {}
        },java.util.concurrent.CompletableFuture.delayedExecutor(25,java.util.concurrent.TimeUnit.SECONDS));
        try {
          byte[] bytes = in.readNBytes(MAX_BYTES+1);
          return bytes.length==0 && request.method().equals("POST") ? JSON.createObjectNode() : parse(bytes);
        } finally { timer.cancel(false); }
      }
    } catch (ConnectException | HttpTimeoutException transientFailure) {
      throw new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw invalid();
    } catch (IOException | IllegalArgumentException malformed) { throw invalid(); }
  }

  private static SourceApiFetchPort.Failure invalid() {
    return new SourceApiFetchPort.Failure("SOURCE_RESPONSE_INVALID",null);
  }

  private static RuntimeException unavailable() {
    return SourceApiService.failure(HttpStatus.SERVICE_UNAVAILABLE,"ROW_SEMANTIC_UNAVAILABLE",false);
  }
}
