package it.comune.trieste.ouf.onboarding.application;

import java.util.Arrays;
import java.util.List;

/** Expected-version edges of csv_execution. Only the worker edges are polled. */
enum RowCsvFlow {
  COMPILE("APPROVED","PREFLIGHT",true),
  PREFLIGHT_ACK("PREFLIGHT","CHECKING",true),
  PUBLISH("CHECKING","PUBLISHED",true),
  READERS("PUBLISHED","INSTALLING",true),
  INSTALL_ACK("INSTALLING","INSTALLED",true),
  GRANT("INSTALLED","EXECUTING",false),
  COMPLETE("EXECUTING","PROMOTING",false),
  BLOCK("EXECUTING","BLOCKED",false),
  PROMOTION("PROMOTING","VISIBLE",true);

  final String from,to;
  private final boolean worker;

  RowCsvFlow(String from,String to,boolean worker) {
    this.from=from;
    this.to=to;
    this.worker=worker;
  }

  static List<String> workers() {
    return Arrays.stream(values()).filter(edge->edge.worker).map(edge->edge.from).toList();
  }

  enum Operation { READ, RAW, HANDOFF, OUTCOME, PROMOTE, RECONCILE }
  enum Gate { ALLOW, WAIT, DENY }

  // READ is Ingestion taking the file, RAW is UDP keeping its original. UDP may ask for a lost original again
  // until the lot is promoted, so RAW outlives the receipt. READ does not.
  // RECONCILE means another observation of the original grant, never a new issue.
  // After receipt HANDOFF also requires a non-empty prefix bound to that exact lot.
  private static final Gate A=Gate.ALLOW, W=Gate.WAIT, D=Gate.DENY;
  private static final java.util.Map<String,List<Gate>> RUN=java.util.Map.of(
      //                  READ RAW HANDOFF OUTCOME PROMOTE RECONCILE
      "APPROVED",   List.of(D,  D,   D,      D,      D,      D),
      "PREFLIGHT",  List.of(D,  D,   D,      D,      D,      D),
      "CHECKING",   List.of(D,  D,   D,      D,      D,      D),
      "PUBLISHED",  List.of(D,  D,   D,      D,      D,      W),
      "INSTALLING", List.of(D,  D,   D,      D,      D,      W),
      "INSTALLED",  List.of(D,  D,   D,      D,      D,      W),
      "EXECUTING",  List.of(A,  A,   A,      A,      W,      A),
      "PROMOTING",  List.of(D,  A,   A,      A,      A,      A),
      "VISIBLE",    List.of(D,  D,   A,      A,      A,      A),
      "BLOCKED",    List.of(D,  D,   A,      A,      D,      A));

  static Gate permission(String phase,Operation operation) {
    var row=RUN.get(phase);
    return row==null?D:row.get(operation.ordinal());
  }

  static void requirePermission(String phase,Operation operation) {
    switch(permission(phase,operation)) {
      case WAIT -> throw RowCsvExecution.pending();
      case DENY -> throw new SecurityException();
      case ALLOW -> {}
    }
  }

  // The closed run request carries no handoff id. UDP must match each member
  // against the count and hash in the same authenticated outcome.
  static void requireRun(String phase,Operation operation,com.fasterxml.jackson.databind.JsonNode outcome) {
    if(!admits(phase,true,outcome!=null)) throw new SecurityException();
    requirePermission(phase,operation);
    if(operation==Operation.HANDOFF && outcome!=null && RowPeriodicGrant.counter(outcome,"handoffCount",0)==0)
      throw new SecurityException();
  }

  // With a receipt only an existing, identical grant can be reconciled.
  static boolean admits(String phase,boolean pair,boolean receipt) {
    return switch(phase) {
      case "INSTALLED" -> !pair && !receipt;
      default -> pair && permission(phase,Operation.RECONCILE)==A && receipt!="EXECUTING".equals(phase);
    };
  }
}
