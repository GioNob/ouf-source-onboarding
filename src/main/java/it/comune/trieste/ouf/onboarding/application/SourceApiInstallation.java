package it.comune.trieste.ouf.onboarding.application;

import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Public display titles supplied with the governed binding installation. Keys are binding IDs. */
@Component
@ConfigurationProperties("ouf.onboarding.source-api")
public class SourceApiInstallation {
  private Map<String,String> bindingTitles=Map.of();
  private Map<String,java.util.Set<String>> snapshotGuarantees=Map.of();
  public void setSnapshotGuarantees(Map<String,java.util.Set<String>> guarantees) { snapshotGuarantees=Map.copyOf(guarantees); }
  java.util.Set<String> guarantees(String bindingRef) {
    return snapshotGuarantees.getOrDefault(bindingRef.substring("gateway://sources/".length()),java.util.Set.of());
  }
  public void setBindingTitles(Map<String,String> titles) { bindingTitles=Map.copyOf(titles); }
  String title(String bindingRef) {
    return bindingTitles.getOrDefault(bindingRef.substring("gateway://sources/".length()), "");
  }
}