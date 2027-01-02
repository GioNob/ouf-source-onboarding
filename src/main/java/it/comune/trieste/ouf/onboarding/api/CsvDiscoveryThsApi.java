package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.CsvDiscoveryOffers;
import it.comune.trieste.ouf.onboarding.application.CsvResponseTime;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/trusted-human/onboarding/api")
@ConditionalOnProperty(name={"ouf.authorization.ths.enabled","ouf.onboarding.row-model.enabled",
    "ouf.onboarding.row-model.v2-enabled","ouf.onboarding.row-model.meaning-metadata-enabled",
    "ouf.onboarding.row-model.discovery-v2-enabled"},havingValue="true")
final class CsvDiscoveryThsApi {
  private final CsvDiscoveryOffers offers;

  CsvDiscoveryThsApi(CsvDiscoveryOffers offers) { this.offers=offers; }

  private static UUID challenge(String id) {
    var challenge=UUID.fromString(id);
    if(!challenge.toString().equals(id)) throw new IllegalArgumentException();
    return challenge;
  }

  @GetMapping("/{id}/discovery")
  ResponseEntity<?> read(@PathVariable String id,HttpServletRequest request) {
    try {
      var actor=SourceApiThs.principal(request);
      var query=request.getQueryString();
      if(query==null || !query.matches("after=(0|[1-9][0-9]{0,15})")) throw new IllegalArgumentException();
      var after=Long.parseLong(query.substring(6));
      var result=new CsvResponseTime().call(()->offers.read(actor,challenge(id),after));
      if(result==null) return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
      return RowModelApi.csvResponse(result);
    } catch(RuntimeException failure) { return RowModelApi.discoveryError(failure,null,true); }
  }

  @PostMapping(value="/{id}/discovery-decision",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> decide(@PathVariable String id,HttpServletRequest request) throws IOException {
    try {
      var actor=SourceApiThs.principal(request);
      if(request.getQueryString()!=null) throw new IllegalArgumentException();
      var bytes=request.getInputStream().readNBytes(4097);
      var result=new CsvResponseTime().call(()->offers.decide(actor,challenge(id),bytes));
      return RowModelApi.csvResponse(result);
    } catch(RuntimeException failure) { return RowModelApi.discoveryError(failure,null,true); }
  }
}
