package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.authorization.OwnerAuthorization;
import it.comune.trieste.ouf.onboarding.application.SourceApiSchemaNotices;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/onboarding/v1/schema-notices")
public class SchemaNoticesApi {
  private final SourceApiSchemaNotices notices;

  public SchemaNoticesApi(SourceApiSchemaNotices notices) {
    this.notices=notices;
  }

  @GetMapping
  public ResponseEntity<Map<String,Object>> page(@RequestParam(defaultValue="OPEN") String state,
      @RequestParam(defaultValue="20") int limit,@RequestParam(required=false) UUID after,HttpServletRequest request) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(notices.page(OwnerAuthorization.bind(request).principal(),state,limit,after));
  }
}
