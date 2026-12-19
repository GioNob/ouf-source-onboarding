package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Reads the published projection with the authenticated person's existing Gateway grant. */
@Component
final class ReviewTermsReader {
  // Leave time for the owner checks inside the existing Gateway review deadline.
  private static final Duration TIMEOUT=Duration.ofSeconds(5);
  private final ObjectMapper json;
  private final URI gateway;
  private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
      .followRedirects(HttpClient.Redirect.NEVER).build();

  ReviewTermsReader(ObjectMapper json,@Value("${ouf.workflow.ths.gateway-base-url:}") String baseUrl) {
    this.json=json;
    gateway=baseUrl.isBlank()?null:WorkflowThsApi.gatewayOrigin(baseUrl);
  }

  boolean verify(ObjectNode card,String authorization) {
    var terms=new PublishedReviewTerms(card);
    if (gateway!=null && authorization!=null && authorization.regionMatches(true,0,"Bearer ",0,7)) {
      long deadline=System.nanoTime()+TIMEOUT.toNanos();
      for (var batch:terms.batches()) {
        long remaining=deadline-System.nanoTime();
        if (remaining<=0) break;
        var uri=gateway.resolve("/api/trusted-human/v1/semantic-published-terms?revisionIds="+String.join(",",batch));
        try {
          var response=WorkflowThsApi.send(http,json,HttpRequest.newBuilder(uri).GET(),authorization,Duration.ofNanos(remaining));
          if (response.statusCode()!=200) break;
          terms.read(json.readTree(response.body()),batch);
        } catch (IOException|ResponseStatusException unavailable) {
          break;
        } catch (InterruptedException stopped) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
    return terms.attachTo(card);
  }
}
