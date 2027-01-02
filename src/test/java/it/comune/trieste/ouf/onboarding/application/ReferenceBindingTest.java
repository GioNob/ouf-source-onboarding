package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.*;
import java.time.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ReferenceBindingTest {
  static final String DEF="""
      {"contract":"ReferenceDefinitionV1","definitionId":"00000000-0000-4000-8000-000000000006","version":1,"revisionId":"00000000-0000-4000-8000-000000000007","origin":"ouf","iri":"https://v.invalid/r","inverseIri":"https://v.invalid/i","domain":"https://v.invalid/a","range":"https://v.invalid/b","maxOut":null,"maxIn":1,"profiles":[{"id":"p1","modes":["identico"],"context":[],"aliases":[],"precise":false}]}
      """;
  static final String EVENT="""
      {"eventId":"00000000-0000-4000-8000-000000000012","action":"INSTALL","binding":{"contract":"ReferenceBindingV1","tenant":"t1","sourceId":"csv-00000000-0000-4000-8000-000000000001","practiceRef":"00000000-0000-4000-8000-000000000002","revision":1,"configurationHash":"sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a","ruleId":"00000000-0000-4000-8000-000000000009","expectedVersion":0,"spec":{"definitionId":"00000000-0000-4000-8000-000000000006","definitionVersion":1,"definitionHash":"sha256:dba00e16362ea4125dbf66fd1f518ac1783fa83ae72c0d6abe337db4ec933443","direction":"OUTBOUND","target":{"sourceId":"csv-00000000-0000-4000-8000-000000000008","type":"https://v.invalid/b"},"profileId":"p1","components":[{"ordinal":1,"from":"https://v.invalid/f","to":"https://v.invalid/k"}],"separator":";","placeholders":["??"],"visibility":"RESTRICTED","precisionConfirmed":false}},"previewHash":"sha256:e1a27f54bd22d438ab83b456df1ea2f9eb093d4b5b7f851676544cd00b67b20b","decisionRef":"00000000-0000-4000-8000-000000000013"}
      """;
  static final String PAGE="""
      {"contract":"ReferenceDoubtsV1","listId":"00000000-0000-4000-8000-000000000040","page":1,"groups":1,"arrivedLater":0,"expiresAt":"2026-12-30T09:15:00Z","nextPage":null,"items":[{"groupId":"00000000-0000-4000-8000-000000000041","version":1,"groupHash":"sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a","ruleId":"00000000-0000-4000-8000-000000000009","ruleVersion":1,"reason":"MULTIPLE","ordinal":1,"original":["A"],"rows":3,"complete":true,"candidates":[{"optionId":"00000000-0000-4000-8000-000000000042","label":"Oggetto sintetico A","detail":null},{"optionId":"00000000-0000-4000-8000-000000000043","label":"Oggetto sintetico B","detail":null}]}]}
      """;
  static final String CHOICE="""
      {"contract":"ReferenceDecisionV1","commandKey":"00000000-0000-4000-8000-000000000044","listId":"00000000-0000-4000-8000-000000000040","page":1,"groupId":"00000000-0000-4000-8000-000000000041","expectedVersion":1,"groupHash":"sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a","choice":"SELECT","optionId":"00000000-0000-4000-8000-000000000042","reason":"CONFIRMED_TARGET"}
      """;
  static ObjectNode read(String text) { return parse(text.getBytes(StandardCharsets.UTF_8)); }
  @Test void frozenDocuments() {
    var event=read(EVENT);
    var binding=(ObjectNode)event.get("binding");
    var def=read(DEF);
    assertEquals(binding.at("/spec/definitionHash").asText(),hash(def));
    ReferenceBindingV1.validate(binding,def);
    var samples=(ArrayNode)read("""
        {"samples":[{"row":0,"values":["A;B;??"]}]}
        """).get("samples");
    var effects=read("""
        {"snapshotHash":"sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a","effects":[{"row":0,"effects":["MATCH","OPEN","IGNORED"]}]}
        """);
    var preview=ReferenceBindingV1.preview(binding,samples,effects);
    assertEquals(event.path("previewHash").asText(),hash(preview));
    assertEquals("sha256:10cef465471fee22883a710f6d77f471c5130ad08c1343197eb40979b329c475",hash(event));
    assertFalse(event.toString().contains("A;B"));
  }
}
