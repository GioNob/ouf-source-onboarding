package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(RowModelApi.PATH)
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled",
    "ouf.onboarding.row-model.csv-reader-proofs-v1"},
    havingValue="true")
final class RowCsvReadinessApi {
  private final RowModelApi api;
  private final RowCsvPractice csv;

  RowCsvReadinessApi(RowModelApi api,RowCsvPractice csv) {
    this.api=api;
    this.csv=csv;
  }

  @RequestMapping(path={"/pin","/csv-evidence","/attest"},method=RequestMethod.HEAD)
  ResponseEntity<Void> probe(HttpServletRequest request) {
    try {
      RowModelApi.privateHeaders(request);
      String scope=request.getHeader("OUF-Ready-Scope");
      String cause=request.getHeader("OUF-Ready-Cause");
      if (request.getQueryString()!=null || request.getContentLengthLong()>0
          || request.getHeader("Transfer-Encoding")!=null || request.getHeader("Content-Type")!=null
          || scope==null || !scope.matches("sha256:[0-9a-f]{64}") || cause==null)
        return empty(400);
      String capability=switch(request.getRequestURI()) {
        case RowModelApi.PIN_PATH -> cause.equals("PIN")?RowCsvPractice.PIN:null;
        case RowModelApi.PATH+"/csv-evidence" -> cause.equals("EVIDENCE")?RowCsvPractice.EVIDENCE:null;
        case RowModelApi.PATH+"/attest" -> cause.equals("ATTEST")?RowModelService.ATTEST:null;
        default -> null;
      };
      if (capability==null) return empty(400);
      long epoch=csv.readerEpoch(()->api.csvActor(request,capability),scope,capability);
      if (epoch<=0) return empty(503);
      return ResponseEntity.noContent().cacheControl(CacheControl.noStore())
          .header("OUF-Ready-Profile","ouf.csv-reader-proofs.v1").header("OUF-Ready-Scope",scope)
          .header("OUF-Ready-Cause",cause).header("OUF-Ready-Epoch",Long.toString(epoch)).build();
    } catch (SecurityException denied) { return empty(403); }
    catch (IllegalArgumentException invalid) { return empty(400); }
    catch (SourceApiFetchPort.Failure failure) {
      if ("SOURCE_ADMISSION_DENIED".equals(failure.code())) return empty(403);
      if (!failure.transientFailure()) return empty(400);
      var response=ResponseEntity.status("SOURCE_RATE_LIMITED".equals(failure.code())?429:503).cacheControl(CacheControl.noStore());
      if (failure.retryAfter()!=null && failure.retryAfter().isPositive())
        response.header(HttpHeaders.RETRY_AFTER,Long.toString(failure.retryAfter().toSeconds()));
      return response.build();
    }
    catch (RuntimeException unavailable) { return empty(503); }
  }

  private static ResponseEntity<Void> empty(int status) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
  }
}
