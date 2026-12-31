package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.CsvResponseTime;
import it.comune.trieste.ouf.onboarding.application.MeaningMetadata;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/** Same session, CSRF filter and HUMAN principal as the CSV rows page. */
@RestController
@RequestMapping("/trusted-human/onboarding/api")
@ConditionalOnProperty(name={"ouf.authorization.ths.enabled","ouf.onboarding.row-model.enabled",
    "ouf.onboarding.row-model.v2-enabled","ouf.onboarding.row-model.meaning-metadata-enabled",
    "ouf.onboarding.row-model.discovery-v2-enabled"},havingValue="true")
public class CsvDiscoveryMeaningThsApi {
  private final MeaningMetadata metadata;

  CsvDiscoveryMeaningThsApi(MeaningMetadata metadata) { this.metadata=metadata; }

  @PostMapping(value="/{id}/discovery-meaning",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> confirm(@PathVariable String id,@RequestBody byte[] body,HttpServletRequest request) {
    try {
      var actor=SourceApiThs.principal(request);
      var challenge=UUID.fromString(id);
      if(!challenge.toString().equals(id) || request.getQueryString()!=null) throw new IllegalArgumentException();
      var receipt=new CsvResponseTime().call(()->metadata.confirm(actor,challenge,body));
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
    } catch(RuntimeException failure) {
      return RowModelApi.discoveryError(failure,null,true);
    }
  }
}
