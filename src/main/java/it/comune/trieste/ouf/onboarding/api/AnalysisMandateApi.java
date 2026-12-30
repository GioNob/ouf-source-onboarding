package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import it.comune.trieste.ouf.onboarding.application.DatabaseFailure;
import it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate;
import it.comune.trieste.ouf.onboarding.authorization.AnalysisMandateRegistry;
import it.comune.trieste.ouf.onboarding.authorization.AnalysisMandateSettings;
import it.comune.trieste.ouf.onboarding.authorization.MandateRecovery;
import it.comune.trieste.ouf.onboarding.application.TlsIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(AnalysisMandateApi.PATH)
@ConditionalOnProperty(name = "ouf.authorization.analysis-mandate.enabled", havingValue = "true")
public class AnalysisMandateApi {
  static final String PATH = "/api/internal/v1/authorization/analysis-mandates";
  private static final Logger LOG = LoggerFactory.getLogger(AnalysisMandateApi.class);
  private static final int MAX_REQUEST = 16_384;
  private final AnalysisMandateSettings settings;
  private final AnalysisMandateRegistry registry;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private MandateRecovery recovery;
  private final ObjectMapper json;

  AnalysisMandateApi(AnalysisMandateSettings settings, AnalysisMandateRegistry registry, ObjectMapper json) {
    this.settings = settings;
    this.registry = registry;
    this.json = json.copy().disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    this.json.coercionConfigFor(LogicalType.Textual)
        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
  }

  @PostMapping(value = "/{action:issue|admit|revoke|expire|read|mine}",
      consumes = "application/json", produces = "application/json")
  public ResponseEntity<?> execute(@PathVariable String action, HttpServletRequest request) {
    var denied = gatewayAuthentication(request);
    if (denied != null) return error(denied.status, denied.name(), null);

    var authorization = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
    if (!"revoke".equals(action) && !"mine".equals(action) && !authorization.isEmpty()) {
      return error(INVALID_REQUEST.status, INVALID_REQUEST.name(), null);
    }
    String bearer = authorization.size() == 1 && validBearer(authorization.getFirst())
        ? authorization.getFirst() : null;
    try {
      var view = switch (action) {
        case "mine" -> {
          if (recovery==null || !settings.isLocal()) throw new SecurityException();
          yield recovery.mine(bearer,body(request,MandateRecovery.Cursor.class));
        }
        case "issue" -> registry.issue(body(request, Issue.class));
        case "admit" -> registry.admit(body(request, Admit.class));
        case "revoke" -> registry.revoke(body(request, Revoke.class), bearer);
        case "expire" -> registry.expire(body(request, Expire.class));
        case "read" -> registry.read(body(request, Read.class));
        default -> throw new IllegalStateException("Unknown mandate route");
      };
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view);
    } catch (Failure e) {
      return error(e.error.status, e.error.name(), e.retryAfter);
    } catch (IOException e) {
      return error(INVALID_REQUEST.status, INVALID_REQUEST.name(), null);
    } catch (SecurityException deniedOperation) {
      return error(OPERATION_DENIED.status, OPERATION_DENIED.name(), null);
    } catch (RuntimeException e) {
      var database = DatabaseFailure.classify(e);
      if (database == DatabaseFailure.NONE) throw e;
      boolean transientFailure = database == DatabaseFailure.TEMPORARY;
      String code = transientFailure ? REGISTRY_UNAVAILABLE.name() : "REGISTRY_FAILURE";
      LOG.warn("Analysis mandate {} failed with {}", action, code);
      return error(transientFailure ? 503 : 500, code, transientFailure ? "5" : null);
    }
  }

  private AnalysisMandate.Error gatewayAuthentication(HttpServletRequest request) {
    if (!request.isSecure() || !(request.getAttribute("jakarta.servlet.request.X509Certificate")
        instanceof X509Certificate[] chain) || chain.length == 0) {
      return GATEWAY_AUTHENTICATION_REQUIRED;
    }
    try {
      String pin = TlsIdentity.of(chain[0]);
      return settings.gatewayCertSha256().equals(pin) ? null : GATEWAY_WORKLOAD_DENIED;
    } catch (GeneralSecurityException e) {
      return GATEWAY_WORKLOAD_DENIED;
    }
  }

  private <T> T body(HttpServletRequest request, Class<T> type) throws IOException {
    byte[] bytes = request.getInputStream().readNBytes(MAX_REQUEST + 1);
    if (bytes.length > MAX_REQUEST) throw new IOException("Mandate request too large");
    try (var parser = json.getFactory().createParser(bytes)) {
      parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
      com.fasterxml.jackson.databind.JsonNode tree = json.readTree(parser);
      if (tree == null || !tree.isObject()
          || tree.has("tableDiscoveryVersion") && !tree.path("tableDiscoveryVersion").isInt()
          || tree.has("discoveryKind") && !tree.path("discoveryKind").isTextual()
          || tree.has("discoveryVersion") && !tree.path("discoveryVersion").isInt())
        throw new IOException("Invalid mandate fields");
      var proof = tree.path("proof");
      if (proof.has("acr") || proof.has("amr")) {
        if (!settings.isLocal() || !proof.path("acr").isTextual()
            || proof.has("amr") && !proof.path("amr").isArray()) {
          throw new IOException("Invalid mandate consent fields");
        }
      }
      T value = json.treeToValue(tree, type);
      if (value == null) throw new IOException("Missing mandate request");
      return value;
    }
  }

  private static boolean validBearer(String value) {
    return value.length() <= 8192 && value.matches("(?i:Bearer) [A-Za-z0-9._~+/-]+=*");
  }

  private static ResponseEntity<?> error(int status, String code, String retryAfter) {
    var response = ResponseEntity.status(status).cacheControl(CacheControl.noStore());
    if (retryAfter != null) response.header(HttpHeaders.RETRY_AFTER, retryAfter);
    return response.body(Map.of("code", code));
  }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ouf.authorization.analysis-mandate.enabled", havingValue = "true")
@EnableConfigurationProperties(AnalysisMandateSettings.class)
class AnalysisMandateSecurity {
  @Bean
  @Order(0)
  SecurityFilterChain analysisMandateChain(HttpSecurity http) throws Exception {
    return http.securityMatcher(AnalysisMandateApi.PATH + "/**")
        .csrf(csrf -> csrf.disable())
        .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        // The controller authenticates the TLS peer. The HUMAN bearer is for the rights authority.
        .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
        .build();
  }
}
