package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService;
import it.comune.trieste.ouf.onboarding.application.RowCsvPractice;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/**
 * The values of a file for the person who loaded it, inside the browser session of the trusted page.
 * It asks its own module directly: there is no owner API, so no bearer token and no chatbot can read them.
 * Neither the answer nor a failure is logged with its content.
 */
@RestController
@RequestMapping("/trusted-human/onboarding/api")
@ConditionalOnProperty(name={"ouf.authorization.ths.enabled","ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},
    havingValue="true")
public class RowCsvValuesThsApi {
  private static final Logger LOG=LoggerFactory.getLogger(RowCsvValuesThsApi.class);
  private final ManagedOnboardingReviewService reviews;
  private final ObjectMapper json;

  RowCsvValuesThsApi(ManagedOnboardingReviewService reviews,ObjectMapper json) {
    this.reviews=reviews;
    this.json=json;
  }

  @GetMapping("/{id}/values") ResponseEntity<?> values(@PathVariable String id,HttpServletRequest request) {
    try {
      var actor=SourceApiThs.principal(request);
      var from=request.getParameterValues("from");
      if (!id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}") || request.getParameterMap().size()!=1
          || from==null || from.length!=1 || !from[0].matches("0|[1-9][0-9]{0,3}")) return error(400,"THS_REVIEW_INVALID");
      return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
          .body(json.writeValueAsBytes(reviews.humanValues(actor,UUID.fromString(id),Integer.parseInt(from[0]))));
    } catch (JsonProcessingException impossible) {
      return failed(impossible,"CSV_VALUES");
    } catch (RuntimeException failure) {
      return refused(failure,"CSV_VALUES");
    }
  }

  /** The closed outcomes of a page that reads the file: neither the answer nor the log quotes it. */
  static ResponseEntity<?> refused(RuntimeException failure,String kind) {
    if (failure instanceof SecurityException) return error(404,kind+"_NOT_VISIBLE");
    var delay=RowCsvPractice.classify(failure).retryDelay();
    if (delay!=null) return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
        .header("Retry-After",Long.toString(Math.max(5,delay.toSeconds()))).body(Map.of("code",kind+"_WAIT"));
    if (failure instanceof DomainFailure known) switch (known.status()) {
      // The same answer for who may not read and for a card that does not exist.
      case FORBIDDEN,NOT_FOUND: return error(404,kind+"_NOT_VISIBLE");
      case BAD_REQUEST: return error(400,"THS_REVIEW_INVALID");
      case GONE: return error(410,"CSV_FILE_GONE");
      case CONFLICT: if ("CSV_FILE_CHANGED".equals(known.code())) return error(409,known.code());
      case PRECONDITION_FAILED:
        var stale=new LinkedHashMap<String,Object>(Map.of("code","THS_REVIEW_STALE_CARD"));
        if ("VERIFYING".equals(known.properties().get("state"))) stale.put("state","VERIFYING");
        // The page follows the card that took the place of this one.
        if (known.properties().get("replacementChallengeId") instanceof UUID next) stale.put("replacementChallengeId",next);
        return ResponseEntity.status(412).cacheControl(CacheControl.noStore()).body(stale);
      default:
    }
    return failed(failure,kind);
  }

  static ResponseEntity<?> failed(Exception failure,String kind) {
    LOG.warn("{}_FAILED {}",kind,failure.getClass().getSimpleName());
    return error(500,kind+"_FAILED");
  }

  static ResponseEntity<?> error(int status,String code) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code",code));
  }
}
