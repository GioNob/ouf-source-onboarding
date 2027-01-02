package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.concurrent.*;

/** Italian names of the official lists offered on a card. Only an aid for the reader: a name that does not arrive
 * is left out, and none takes part in the verified terms, the fingerprints or the decision. */
final class VocabularyTitles implements AutoCloseable {
  private static final int MAX_LENGTH=200;
  private final Map<String,String> lists=new LinkedHashMap<>(); // revision -> IRI
  private final Map<String,String> titles=new ConcurrentHashMap<>(); // IRI -> title
  private final long deadline;
  private final FutureTask<Void> reading;

  interface Lookup { void read(VocabularyTitles titles,long deadline); }

  /** Takes the revisions off the card and starts reading beside the verification of the terms. */
  VocabularyTitles(ObjectNode card,long deadline,Lookup lookup) {
    this.deadline=deadline;
    var revisions=card.path("vocabularyRevisions");
    for (var column:card.at("/meaningReview/columns")) for (var option:column.path("options")) {
      var iri=option.path("vocabulary").asText();
      if (revisions.hasNonNull(iri)) lists.put(revisions.get(iri).asText(),iri);
    }
    card.remove("vocabularyRevisions");
    reading=new FutureTask<>(()->lookup.read(this,deadline),null);
    if (lists.isEmpty()) reading.cancel(false);
    else Thread.ofVirtual().name("vocabulary-titles").start(reading);
  }

  List<String> revisions() { return List.copyOf(lists.keySet()); }

  void read(JsonNode response,List<String> batch) {
    for (var term:response.path("terms")) {
      var revision=term.path("revisionId").asText();
      var iri=lists.get(revision);
      if (!batch.contains(revision) || !iri.equals(term.path("semanticId").textValue())
          || !"VOCABULARY".equals(term.path("artifactType").textValue())) continue;
      var title=plain(term.at("/label/it").asText(""));
      if (!title.isEmpty()) titles.put(iri,title);
    }
  }

  // Third-party text: one bounded line, without invisible characters that could reorder the sentence around it.
  private static String plain(String text) {
    var line=text.replaceAll("\\p{Cf}","").replaceAll("[\\p{Cc}\\p{Z}]+"," ").strip();
    return line.codePointCount(0,line.length())<=MAX_LENGTH?line
        :line.substring(0,line.offsetByCodePoints(0,MAX_LENGTH)).strip()+"…";
  }

  void attachTo(ObjectNode card) {
    try {
      if (!reading.isCancelled()) reading.get(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException|TimeoutException unavailable) {
      // The card keeps the names already read.
    }
    if (!titles.isEmpty()) {
      var shown=((ObjectNode)card.get("meaningReview")).putObject("vocabularyTitles");
      titles.forEach(shown::put);
    }
  }

  @Override public void close() { reading.cancel(true); }
}
