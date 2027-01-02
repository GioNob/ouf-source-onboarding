package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SourceApiSchemaV2Test {
  private ObjectNode api(String doc) {
    var api = JSON.createObjectNode().put("operation","list").put("version","2").put("typeName","Envelope");
    api.set("document",parse(doc.getBytes(StandardCharsets.UTF_8)));
    return api;
  }

  @Test void escapedTokensLocalReuseAndArrayAncestors() {
    var api = api("""
        {"openapi":"3.1.0","components":{"schemas":{
          "Envelope":{"type":"object","required":["a/b~","rows"],"x-primary-key":["a/b~"],"properties":{
            "a/b~":{"$ref":"#/components/schemas/a~1b","description":"override"},
            "rows":{"type":"array","minItems":1,"items":{"type":"object","required":["v"],
              "properties":{"v":{"$ref":"#/components/schemas/a~1b"}}}},
            "extra":{"type":["integer","null"],"enum":[null,2],"minimum":0}}},
          "a/b":{"type":"string","format":"date","minLength":1,"description":"shared"}}}}
        """);
    var v = SourceApiSchemaV2.project("2",api);
    assertThat(v.columns()).hasSize(3);
    var first = v.columns().getFirst();
    assertThat(first.path("field").asText()).isEqualTo("/a~1b~0");
    assertThat(first.path("description").asText()).isEqualTo("override");
    assertThat(first.at("/constraints/minLength").asInt()).isOne();
    assertThat(first.path("required").booleanValue()).isTrue();
    assertThat(v.columns().get(1).path("nullable").booleanValue()).isTrue();
    var repeated = v.columns().getLast();
    assertThat(repeated.path("field").asText()).isEqualTo("/rows/*/v");
    assertThat(repeated.path("format").asText()).isEqualTo("date");
    assertThat(repeated.path("description").asText()).isEqualTo("shared");
    assertThat(repeated.path("repeated").booleanValue()).isTrue();
    assertThat(repeated.path("required").booleanValue()).isTrue();
    ((ObjectNode)api.at("/document/components/schemas/a~1b")).put("description","revised");
    assertThat(SourceApiSchemaV2.project("2",api).schemaHash()).isNotEqualTo(v.schemaHash());
  }

  @Test void unrepresentableTypesFailExplicitly() {
    rejects("{\"$ref\":\"#\"}", "API_REF_CYCLE");
    rejects("{\"$defs\":{\"x\":{\"$ref\":\"#/$defs/x\"}},\"$ref\":\"#/$defs/x\"}", "API_REF_CYCLE");
    rejects("{\"$ref\":\"other.json#/x\"}", "API_REF_EXTERNAL");
    rejects("{\"$ref\":\"#/absent\"}", "API_REF_MISSING");
    rejects("{\"anyOf\":[]}", "API_COMPOSITION_UNSUPPORTED");
    rejects("{\"oneOf\":[]}", "API_COMPOSITION_UNSUPPORTED");
    rejects("{\"allOf\":[]}", "API_COMPOSITION_UNSUPPORTED");
    rejects("{\"properties\":{\"x\":{\"type\":\"string\",\"maxProperties\":1}}}", "API_CONSTRAINT_UNSUPPORTED");
    rejects("{\"properties\":{\"x\":{\"type\":\"integer\",\"enum\":[true]}}}", "ENUM_TYPE");
    rejects("{\"properties\":{\"x\":{\"type\":\"array\",\"minItems\":2,\"maxItems\":1,\"items\":{\"type\":\"boolean\"}}}}", "ARRAY_BOUNDS");
    rejects("{\"x-primary-key\":[\"x\"],\"required\":[\"x\"],\"properties\":{\"x\":{\"type\":\"string\",\"nullable\":true}}}", "API_KEY");
  }

  private void rejects(String doc,String code) {
    assertThatThrownBy(() -> SourceApiSchemaV2.project("v",api(doc))).isInstanceOf(IllegalArgumentException.class).hasMessage(code);
  }

  @Test void projectionDescriptionOnlyChangesTheV2Digest() throws Exception {
    var vector=RowModelContractTest.fixture("casi-riferimento/prima");
    var source=vector.at("/model/source");
    ObjectNode projection=source.get("projection").deepCopy();
    projection.set("document",vector.at("/input/api/documento"));
    var body=parse("""
        {"collection":"source","schemaVersion":"v1","fieldsSha256":"native","key":["sigla"],
         "fields":[{"name":"sigla","type":"string","nullable":false,"description":"native"}]}
        """.getBytes(StandardCharsets.UTF_8));
    body.set("projection",projection);
    var before=SourceApiSchema.schema(body,"source",JSON);
    String digest=SourceApiSchemaV2.project("v1",projection).schemaHash();
    var description=projection.findParent("description");
    ((ObjectNode)description).put("description","revised");
    assertThat(SourceApiSchema.schema(body,"source",JSON)).isEqualTo(before);
    assertThat(SourceApiSchemaV2.project("v1",projection).schemaHash()).isNotEqualTo(digest);
  }

  @Test void v1HasItsOriginalFourAttributeWireAndColumnMaterial() {
    var body = parse("""
        {"collection":"source","schemaVersion":"v1","fieldsSha256":"ignored","key":[],
         "fields":[{"name":"p","type":"string","nullable":true,"description":"native"}]}
        """.getBytes(StandardCharsets.UTF_8));
    var nativeSchema = SourceApiSchema.schema(body,"source",JSON);
    assertThat(SourceApiSchema.columns(nativeSchema).getFirst()).containsOnlyKeys(
        "ordinal","name","nativeType","dataType","nullable","distinctCount","role","accessLabel","baseType");
    ((ObjectNode)body.at("/fields/0")).put("format","date");
    assertThatThrownBy(() -> SourceApiSchema.schema(body,"source",JSON)).isInstanceOf(SourceApiSchema.Unreadable.class);
  }
}
