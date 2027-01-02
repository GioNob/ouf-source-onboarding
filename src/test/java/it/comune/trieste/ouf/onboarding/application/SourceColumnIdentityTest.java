package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class SourceColumnIdentityTest {
  private static Map<String,UUID> refs(List<SourceColumnIdentity.Column> columns) {
    var out=new LinkedHashMap<String,UUID>();
    columns.forEach(c->out.put(c.field(),c.ref()));
    return out;
  }

  @Test void onlyExactNamesInTheDirectBaseSurviveRegardlessOfPositionKeyExclusionOrIri() {
    var names=List.of("key1","key2","excluded","old","value");
    var base=refs(SourceColumnIdentity.plan(names,Map.of(),Map.of()));
    var other=refs(SourceColumnIdentity.plan(names,Map.of(),Map.of()));
    assertThat(base.values()).doesNotHaveDuplicates().doesNotContainAnyElementsOf(other.values());
    var next=SourceColumnIdentity.plan(List.of("value","excluded","key2","key1","Old","new"),base,base);
    assertThat(next).extracting(SourceColumnIdentity.Column::ordinal).containsExactly(0,1,2,3,4,5);
    assertThat(refs(next)).containsAllEntriesOf(Map.of("value",base.get("value"),"excluded",base.get("excluded"),
        "key1",base.get("key1"),"key2",base.get("key2")));
    assertThat(next.subList(4,6)).allSatisfy(c->{
      assertThat(c.ref()).isNotIn(base.values());
      assertThat(c.possible()).isNull();
    });
    var back=SourceColumnIdentity.plan(List.of("old"),refs(next),base).getFirst();
    assertThat(back.ref()).isNotIn(base.values()).isNotIn(refs(next).values());
    assertThat(back.possible()).isEqualTo(base.get("old"));
  }

  @Test void structuredFieldsAreExactPointersAndDoNotChangeTheProjection() {
    var api=JSON.createObjectNode().put("operation","list").put("version","2").put("typeName","Envelope");
    var doc=api.putObject("document").put("type","object");
    doc.putArray("required").add("id");
    doc.putArray("x-primary-key").add("id");
    var props=doc.putObject("properties");
    props.putObject("id").put("type","integer");
    props.putObject("rows").put("type","array").putObject("items").put("type","object")
        .putObject("properties").putObject("a/b").put("type","string");
    var projection=SourceApiSchemaV2.project("2",api);
    var before=canonical(projection.projection());
    assertThat(SourceColumnIdentity.paths(projection)).containsExactly("/id","/rows/*/a~1b");
    assertThat(canonical(projection.projection())).isEqualTo(before);
  }
}
