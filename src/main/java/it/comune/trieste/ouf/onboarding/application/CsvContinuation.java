package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** One public snapshot per practice revision. Never derive a public digest from the restored private model. */
record CsvContinuation(UUID practice,String source,String profile,int version,int revision,
                       String basis,UUID receipt,String challengeStatus) {
  static CsvContinuation of(UUID practice,JsonNode source,int version,int revision,String basis,UUID receipt,String status) {
    return new CsvContinuation(practice,source.required("sourceId").asText(),hash(CodelistChatProjection.source(source)),
        version,revision,basis,receipt,status==null?"NONE":status);
  }

  private Map<String,Object> read() {
    return SourceApiConversation.call("source.onboarding.read",
        Map.of("sourceId",source,"onboardingVersionId",practice.toString()),
        "CSV_READ_PRACTICE","Rileggi questa pratica e verifica la revisione prima di continuare.");
  }

  Map<String,Object> result(String state) {
    var out=new LinkedHashMap<String,Object>();
    out.put("onboardingVersionId",practice);
    out.put("practiceRef",practice);
    out.put("sourceId",source);
    out.put("profileHash",profile);
    out.put("version",version);
    out.put("revision",revision);
    out.put("challengeStatus",challengeStatus);
    if (basis!=null) out.put("basisHash",basis);
    if (receipt!=null) out.put("receiptRef",receipt);
    out.put("state",state);
    out.put("terminal",false);
    out.put("next",RowSchema.next(read()));
    out.put("resume",out.get("next"));
    return out;
  }

  Map<String,Object> verification() {
    var next=SourceApiNext.step("POLL","CSV_VERIFYING","La verifica della tabella è in corso.");
    next.put("tool","source.onboarding.read");
    next.put("arguments",read().get("arguments"));
    next.put("terminalStates",List.of("VERIFIED","IN_REVIEW","BLOCKED","STALE","HELD"));
    next.put("pollAfterSeconds",5);
    return next;
  }

  static void finish(Map<String,Object> out,CsvPracticeState state) {
    boolean terminal=switch(state) {
      case REJECTED, CURRENT, REPLACED, REVOKED, WITHDRAWN -> true;
      case PUBLISHED -> !Boolean.TRUE.equals(out.get("anomalyReviewPending"));
      case PREPARING, TO_CORRECT, CHANGES_REQUESTED, IN_REVIEW, LOADING, WAITING, STOPPED -> false;
    };
    out.put("terminal",terminal);
    if (terminal) out.remove("resume");
    RowSchema.next(out.get("next"));
  }

  /** No challenge is issued for a proposal returned before verification. */
  Map<String,Object> refusal(String code,String url) {
    var out=result("RETURNED");
    if (url!=null) out.put("reviewUrl",url);
    var message=url!=null?"Controlla nella scheda THS le righe in quarantena.":
        "CODELIST_ABSTAIN".equals(code)?"Rivedi il vocabolario della colonna indicata e ripresenta la proposta.":
        "Chiedi quale chiave identifica la riga e ripresenta la proposta dopo la scelta.";
    out.put("next",RowSchema.next(SourceApiNext.blocked(code,url==null?"AGENT":"HUMAN_THS",List.of(),message)));
    return out;
  }

  static void anomalies(Map<String,Object> out,String url,boolean reviewed) {
    out.put("anomalyReviewPending",!reviewed);
    if (reviewed) return;
    out.put("reviewUrl",url);
    out.put("next",SourceApiNext.blocked("CSV_VISIBLE_ANOMALIES","HUMAN_THS",List.of(),
        "Apri la scheda THS e verifica le anomalie prima di proseguire con i dati pubblicati."));
  }
}
