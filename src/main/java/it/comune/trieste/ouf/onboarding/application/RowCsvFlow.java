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

  // With a receipt only an existing, identical grant can be reconciled.
  static boolean admits(String phase,boolean pair,boolean receipt) {
    return switch(phase) {
      case "INSTALLED" -> !pair && !receipt;
      case "EXECUTING" -> pair && !receipt;
      case "PROMOTING","VISIBLE","BLOCKED" -> pair && receipt;
      default -> false;
    };
  }
}
