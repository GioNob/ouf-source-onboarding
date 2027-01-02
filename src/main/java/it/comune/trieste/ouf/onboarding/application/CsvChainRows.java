package it.comune.trieste.ouf.onboarding.application;

import java.util.*;
import java.util.regex.Pattern;
import org.springframework.core.env.Environment;

/**
 * The rows that one CSV file may have, in every module it goes through. A file is worth accepting only if all of them
 * take it, so the lowest number is the one in force. The numbers of the others come from the installation: nobody
 * finds out after an approval that one of them is smaller.
 */
record CsvChainRows(int own,Map<String,Integer> others) {
  static final String OWN="ouf.onboarding.row-model.csv-max-rows", OTHERS="ouf.onboarding.row-model.csv-module-max-rows";
  static final List<String> MODULES=List.of("gateway","ingestion","udp");
  private static final Pattern ENTRY=Pattern.compile("([a-z]+)=([1-9][0-9]{0,8})");

  static CsvChainRows of(Environment env) {
    return new CsvChainRows(env.getProperty(OWN,Integer.class,CsvLimits.DEFAULT.maxRows()),read(env.getProperty(OTHERS,"")));
  }

  private static Map<String,Integer> read(String text) {
    var out=new TreeMap<String,Integer>();
    if (text.isBlank()) return out;
    for (var part:text.split(",",-1)) {
      var entry=ENTRY.matcher(part.strip());
      if (!entry.matches() || !MODULES.contains(entry.group(1)) || out.put(entry.group(1),Integer.valueOf(entry.group(2)))!=null)
        throw new IllegalArgumentException(OTHERS+" must be like gateway=10000,ingestion=10000,udp=10000");
    }
    return out;
  }

  int effective() { return others.values().stream().mapToInt(Integer::intValue).reduce(own,Math::min); }

  /** ALIGNED, DIFFERENT, or INCOMPLETE when a module has not been declared. */
  String state() {
    if (others.values().stream().anyMatch(rows->rows!=own)) return "DIFFERENT";
    return others.keySet().containsAll(MODULES)?"ALIGNED":"INCOMPLETE";
  }

  Map<String,Object> modules() {
    var out=new TreeMap<String,Object>(others);
    out.put("onboarding",own);
    for (var module:MODULES) out.putIfAbsent(module,"NOT_DECLARED");
    return out;
  }
}
