package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.function.BiConsumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Reads the published projection with the authenticated person's existing Gateway grant. */
@Component
final class ReviewTermsReader {
  // Leave time for the owner checks inside the existing Gateway review deadline.
  private static final Duration TIMEOUT=Duration.ofSeconds(15);
  // Names of the official lists are only an aid: they run beside the terms and stop well before them.
  private static final Duration TITLES_TIMEOUT=Duration.ofSeconds(2);
  private final ObjectMapper json;
  private final URI gateway;
  private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
      .followRedirects(HttpClient.Redirect.NEVER).build();

  ReviewTermsReader(ObjectMapper json,@Value("${ouf.workflow.ths.gateway-base-url:}") String baseUrl) {
    this.json=json;
    gateway=baseUrl.isBlank()?null:WorkflowThsApi.gatewayOrigin(baseUrl);
  }

  boolean verify(ObjectNode card,String authorization) {
    return verify(card,authorization,new ThsRetryAfter());
  }

  boolean verify(ObjectNode card,String authorization,ThsRetryAfter wait) {
    return verify(card,authorization,wait,null);
  }

  boolean verify(ObjectNode card,String authorization,ThsRetryAfter wait,java.util.Set<String> discovery) {
    var terms=new PublishedReviewTerms(card,discovery);
    read(terms.batches(),authorization,System.nanoTime()+OwnerWindow.nested(TIMEOUT,25).toNanos(),terms::read,wait);
    return terms.attachTo(card);
  }

  VocabularyTitles titles(ObjectNode card,String authorization,ThsRetryAfter wait) {
    return new VocabularyTitles(card,System.nanoTime()+TITLES_TIMEOUT.toNanos(),(titles,deadline)->
        read(PublishedReviewTerms.batches(titles.revisions()),authorization,deadline,titles::read,wait));
  }

  private void read(List<List<String>> batches,String authorization,long deadline,BiConsumer<JsonNode,List<String>> reader,ThsRetryAfter wait) {
    if (gateway!=null && authorization!=null && authorization.regionMatches(true,0,"Bearer ",0,7)) {
      for (var batch:batches) {
        long remaining=deadline-System.nanoTime();
        if (remaining<=0) break;
        var uri=gateway.resolve("/api/trusted-human/v1/semantic-published-terms?revisionIds="+String.join(",",batch));
        try {
          var response=WorkflowThsApi.send(http,json,HttpRequest.newBuilder(uri).GET(),authorization,Duration.ofNanos(remaining));
          if (response.statusCode()!=200) {
            wait.observe(response.retryAfter());
            break;
          }
          reader.accept(json.readTree(response.body()),batch);
        } catch (IOException|ResponseStatusException unavailable) {
          break;
        } catch (InterruptedException stopped) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
  }
}
