package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.concurrent.*;
import java.util.function.Supplier;

/**
 * The checks of Ingestion and UDP on the same candidate. Each of them reads the whole file, on its own, so they are
 * asked together. Not for the callers that must accept the first answer before asking for the second one.
 */
final class RowBothChecks {
  private RowBothChecks() {}

  /** The two answers, in this order. No call outlives this one, and a refusal of the first is never hidden. */
  static ArrayNode ask(Supplier<? extends JsonNode> ingestion,Supplier<? extends JsonNode> udp) {
    var proofs=RowJson.JSON.createArrayNode();
    var second=new FutureTask<JsonNode>(udp::get);
    Thread.ofVirtual().name("check-udp").start(second);
    try {
      proofs.add(ingestion.get());
    } catch(RuntimeException refused) {
      try {
        answer(second);
      } catch(RuntimeException other) {
        throw both(refused,other);
      }
      throw refused;
    }
    return proofs.add(answer(second));
  }

  /** The first decides, unless both only ask to wait: then the longer wait does. */
  static RuntimeException both(RuntimeException first,RuntimeException second) {
    if(first==second) return first;
    var wait=RowCsvPractice.dependencyDelay(first);
    var other=RowCsvPractice.dependencyDelay(second);
    boolean longer=wait!=null && other!=null && other.compareTo(wait)>0;
    boolean preferSecond=!RowRetry.closes(first) && (RowRetry.closes(second) || longer);
    var thrown=preferSecond?second:first;
    thrown.addSuppressed(preferSecond?first:second);
    return thrown;
  }

  private static JsonNode answer(FutureTask<JsonNode> asked) {
    try {
      return asked.get();
    } catch(ExecutionException failed) {
      if(failed.getCause() instanceof RuntimeException same) throw same;
      if(failed.getCause() instanceof Error fatal) throw fatal;
      throw new IllegalStateException("CSV_CHECK",failed.getCause());
    } catch(InterruptedException stopped) {
      Thread.currentThread().interrupt();
      asked.cancel(true);
      throw RowCsvExecution.pending();
    }
  }
}
