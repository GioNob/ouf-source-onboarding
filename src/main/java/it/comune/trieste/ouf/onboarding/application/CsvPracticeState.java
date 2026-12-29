package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ManagedMcpObservation.*;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The state of a CSV practice as every reading tells it. The stored version stays a draft until the publication, so it
 * says nothing about the practice: only the recorded phase, the run and what closed it do. Onboarding compiles the
 * execution sections of a CSV, so no state here asks the caller for them.
 */
enum CsvPracticeState {
  /** Opened, under check or checked: the analysis of the file carries it on. */
  PREPARING(State.DRAFT,Reason.CSV_REQUIREMENTS_COMPILED,Action.READ_AGAIN),
  /** A check or a changed catalog asks for a new proposal, from the same analysis. */
  TO_CORRECT(State.DRAFT,Reason.CSV_REQUIREMENTS_REMAIN,Action.READ_AGAIN),
  CHANGES_REQUESTED(State.CHANGES_REQUESTED,Reason.CSV_REQUIREMENTS_REMAIN,Action.READ_AGAIN),
  /** The card decides the reason: open, expired or waiting for its terms. */
  IN_REVIEW(State.IN_REVIEW,Reason.REVIEW_UNAVAILABLE,Action.NONE),
  REJECTED(State.REJECTED,Reason.REVIEW_REJECTED,Action.NONE),
  /** Approved: it goes on by itself up to the publication. */
  LOADING(State.APPROVED,Reason.READINESS_IN_PROGRESS,Action.READ_AGAIN),
  /** Approved: a service does not answer and the next attempt is already set. */
  WAITING(State.APPROVED,Reason.READINESS_BACKOFF,Action.READ_AGAIN),
  /** Approved, then stopped for a recorded reason. The message names it. */
  STOPPED(State.APPROVED,Reason.READINESS_BLOCKED,Action.NONE),
  PUBLISHED(State.ACTIVE,Reason.PUBLICATION_ACTIVE,Action.NONE),
  CURRENT(State.CURRENT,Reason.CSV_ALREADY_CURRENT,Action.NONE),
  /** Another practice of the same person publishes the same content. */
  REPLACED(State.SUPERSEDED,Reason.PUBLICATION_SUPERSEDED,Action.NONE),
  /** The authorization was withdrawn, or the source disabled before the publication. */
  REVOKED(State.REVOKED,Reason.PUBLICATION_REVOKED,Action.NONE),
  /** A person withdrew the publication, and every recipient has confirmed. Until then it is WAITING. */
  WITHDRAWN(State.WITHDRAWN,Reason.PUBLICATION_WITHDRAWN,Action.NONE);

  private final State state;
  private final Reason reason;
  private final Action action;

  CsvPracticeState(State state,Reason reason,Action action) {
    this.state=state;
    this.reason=reason;
    this.action=action;
  }

  /** Up to the decision of the person. The approved practice is told by its run. */
  static CsvPracticeState of(RowCsvPractice.Phase phase) {
    return switch (phase) {
      case DRAFT, VERIFYING, PASS -> PREPARING;
      case BLOCKED, STALE -> TO_CORRECT;
      case CHANGES_REQUESTED -> CHANGES_REQUESTED;
      case IN_REVIEW -> IN_REVIEW;
      case REJECTED -> REJECTED;
      case CURRENT -> CURRENT;
      case APPROVED -> LOADING;
    };
  }

  /** From the approval on. A closure counts more than the phase it interrupted. */
  static CsvPracticeState of(String phase,String closure,boolean waiting) {
    if (closure!=null) return switch (closure) {
      case "REVOKED" -> REVOKED;
      case "SUPERSEDED", "DUPLICATE" -> REPLACED;
      default -> STOPPED;
    };
    return switch (phase) {
      case "VISIBLE" -> PUBLISHED;
      case "BLOCKED" -> STOPPED;
      default -> waiting?WAITING:LOADING;
    };
  }

  Map<String,Object> observe(Map<String,Object> body) {
    if (this==PUBLISHED && Boolean.TRUE.equals(body.get("anomalyReviewPending")))
      return with(body,state,reason,Action.HUMAN_RECHECK,Action.READ_AGAIN);
    return this==IN_REVIEW?ManagedMcpObservation.version(body,false):with(body,state,reason,action);
  }

  /** For a caller who may know the state and not the content of the analysis. A card without its link cannot be decided. */
  static Map<String,Object> summary(Map<String,Object> body) {
    var out=new LinkedHashMap<String,Object>();
    for (String field:List.of("sourceId","onboardingVersionId","state","version","lockVersion","revision","profileHash",
        "workflowState","reasonCode","allowedActions")) out.put(field,body.get(field));
    return out.get("workflowState")==State.IN_REVIEW?with(out,State.IN_REVIEW,Reason.REVIEW_UNAVAILABLE):out;
  }
}
