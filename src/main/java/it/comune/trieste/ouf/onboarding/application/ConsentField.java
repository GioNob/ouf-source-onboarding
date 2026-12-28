package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.IOException;

/** Jackson otherwise maps both an omitted node and an explicit JSON null to NullNode. */
public final class ConsentField extends JsonDeserializer<JsonNode> {
  @Override public JsonNode deserialize(JsonParser parser,DeserializationContext context) throws IOException {
    return context.readTree(parser);
  }
  @Override public JsonNode getAbsentValue(DeserializationContext context) { return MissingNode.getInstance(); }
  @Override public JsonNode getNullValue(DeserializationContext context) { return NullNode.instance; }
}
