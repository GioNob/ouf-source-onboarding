package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import it.comune.trieste.ouf.authorization.PrincipalContext;

/** Installed by the evidence custodian. Check the original grant, field, purpose and period on each read. */
public interface RowDistinctEvidence {
  Optional<ArrayNode> authorized(PrincipalContext actor,JsonNode event,JsonNode review,JsonNode codelist);
}
