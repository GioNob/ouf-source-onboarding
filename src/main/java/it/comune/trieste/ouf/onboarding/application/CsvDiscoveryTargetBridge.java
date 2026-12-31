package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;

/** Convert exactly one verified alternative into the existing, HUMAN-driven term journal. */
final class CsvDiscoveryTargetBridge {
  private CsvDiscoveryTargetBridge() {}

  static ObjectNode plan(RowCsvPractice.TermContext c,int ordinal,ObjectNode verified) {
    require(c.editable() && "VALUE".equals(c.columns().path(ordinal).path("use").textValue()),CONTEXT);
    var published=verified.required("published");
    ObjectNode p;
    if(!published.isNull()) {
      var reuse=JSON.createObjectNode().put("ordinal",ordinal).put("refresh",true);
      reuse.set("revisionId",published.required("revisionId"));
      p=RowCsvTermPlans.reuse(reuse,c);
      p.set("discoveryPublication",published.deepCopy());
    } else {
      p=empty();
      RowCsvTermPlans.bind(p,c);
      var item=p.withArray("items").addObject().put("ordinal",ordinal).put("itemId",UUID.randomUUID().toString());
      item.set("discovery",verified);
      item.putObject("create").put("artifactType","PROPERTY").set("semanticId",verified.required("semanticId"));
      var adopt=item.putObject("adopt");
      var args=adopt.putObject("Arguments").put("commandKey",UUID.randomUUID().toString());
      args.set("analysisId",verified.required("analysisId"));
      args.set("assessRef",verified.required("assessRef"));
      adopt.set("TableContext",verified.required("context"));
      move(p,State.PREPARING);
    }
    return p;
  }

  static void protect(JsonNode earlier,JsonNode proposed,JsonNode choices) {
    if(RowCsvMeanings.carry(proposed,choices,earlier).size()!=choices.size())
      throw SourceApiConversation.conflict("DISCOVERY_SELECTION_CONFLICT");
  }

  // Only restore a displaced local alternative. Never transplant an old assessment
  // into a new release. The resulting document goes through full validation again.
  static ObjectNode reserve(JsonNode earlier,ObjectNode proposed,JsonNode choices,JsonNode targets) {
    var result=proposed.deepCopy();
    for(var target:targets.required("columns")) {
      int n=target.get("ordinal").intValue();
      var column=result.path("columns").path(n);
      for(var choice:choices) {
        if(n!=choice.path("ordinal").asInt() || !"SELECT".equals(choice.path("action").textValue())
            || !RowCsvMeanings.carry(result,JSON.createArrayNode().add(choice),earlier).isEmpty()) continue;
        var old=RowCsvMeanings.selected(earlier.path("columns").path(n),choice);
        for(var e:old.path("evidence")) if(e.path("id").asText().startsWith("assessment-"))
          throw SourceApiConversation.conflict("DISCOVERY_SELECTION_CONFLICT");
        var options=((ObjectNode)column).withArray("options");
        options.add(old.deepCopy());
        int i=options.size()-2;
        while(options.size()>5 || size(result)>1048576) {
          while(i>=0 && target.get("semanticId").equals(options.get(i).at("/leaf/target/propertyIri"))) i--;
          if(i<0) throw SourceApiConversation.conflict("DISCOVERY_SELECTION_CONFLICT");
          options.remove(i--);
          ((ObjectNode)column).put("complete",false);
        }
      }
    }
    protect(earlier,result,choices);
    return result;
  }

  static void revisions(CsvMeaningHistory.Plan old,CsvMeaningHistory.Plan next,JsonNode choices) {
    for(var choice:choices) {
      var option=RowCsvMeanings.selected(old.offers().path("columns").path(choice.get("ordinal").intValue()),choice);
      if(option==null) continue;
      for(var iri:CsvMeaningCatalog.references(option))
        if(!old.references().path(iri).equals(next.references().get(iri)))
          throw SourceApiConversation.conflict("DISCOVERY_SELECTION_CONFLICT");
    }
  }
}
