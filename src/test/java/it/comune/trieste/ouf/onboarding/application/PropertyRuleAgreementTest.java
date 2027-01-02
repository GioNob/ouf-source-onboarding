package it.comune.trieste.ouf.onboarding.application;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import java.util.*;
import org.junit.jupiter.api.*;

/** MCP reads the same file in TestPropertyRuleAgreesWithTheOwner. A change here needs the same change there. */
class PropertyRuleAgreementTest {
  @TestFactory
  List<DynamicTest> cases() throws Exception {
    var tests=new ArrayList<DynamicTest>();
    try(var file=getClass().getResourceAsStream("/property-rule-v1.json")) {
      for(var one:new ObjectMapper().readTree(file).required("cases"))
        tests.add(DynamicTest.dynamicTest(one.required("name").asText(),()->{
          var expected=one.required("conflict").textValue();
          assertEquals(expected,RowCsvCompiler.PropertyIndex.mismatch(one.required("left"),one.required("right")));
          assertEquals(expected,RowCsvCompiler.PropertyIndex.mismatch(one.required("right"),one.required("left")));
        }));
    }
    assertFalse(tests.isEmpty());
    return tests;
  }
}
