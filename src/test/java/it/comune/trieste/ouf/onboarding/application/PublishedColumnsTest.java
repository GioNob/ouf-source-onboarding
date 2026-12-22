package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class PublishedColumnsTest {
  @Test void linkedOnlyFromApprovedPublicLeaves() throws Exception {
    var model=new ObjectMapper().readTree("""
        {"plan":{"leaves":[
          {"field":"nome","action":"INCLUDE","dataAccessLabel":"OPEN","target":{"node":"record","propertyIri":"a"}},
          {"field":"specie","action":"INCLUDE","dataAccessLabel":"OPEN","target":{"node":"categoria","propertyIri":"c"}},
          {"field":"comune","action":"INCLUDE","dataAccessLabel":"OPEN","target":{"node":"comune","propertyIri":"a"}},
          {"field":"privata","action":"INCLUDE","dataAccessLabel":"RESTRICTED","target":{"node":"categoria","propertyIri":"d"}},
          {"field":"scartata","action":"EXCLUDE","dataAccessLabel":"OPEN","target":{"node":"categoria","propertyIri":"e"}}
        ]}}
        """);
    assertThat(RowCsvPractice.linkedColumns(model)).containsExactly("specie","comune");
  }
}
