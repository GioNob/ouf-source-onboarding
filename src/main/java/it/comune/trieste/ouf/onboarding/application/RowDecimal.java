package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import java.math.BigDecimal;

final class RowDecimal {
  private static final Set<String> LIMITS=Set.of("minimum","maximum","exclusiveMinimum","exclusiveMaximum","multipleOf");

  static JsonNode exact(JsonNode value) {
    if (!value.isNumber()) return value;
    require(!value.isFloatingPointNumber() || value.isBigDecimal(),"DECIMAL_TYPE");
    BigDecimal n=value.decimalValue().stripTrailingZeros();
    bounds(n);
    if (n.scale()<=0 && n.abs().compareTo(BigDecimal.valueOf(1L<<53))<0) {
      long l=n.longValueExact();
      return (int)l==l ? IntNode.valueOf((int)l) : LongNode.valueOf(l);
    }
    return JSON.createObjectNode().put("decimal",n.toPlainString());
  }

  private static void bounds(BigDecimal n) {
    require(n.scale()<=18 && n.precision()-(long)Math.min(0,n.scale())<=38,"DECIMAL_RANGE");
  }

  static BigDecimal number(JsonNode node) {
    if (node.isIntegralNumber()) return node.decimalValue();
    var text=node.path("decimal").asText();
    require(node.size()==1 && text.length()<=58 && text.matches("0|-?(?:[1-9][0-9]*|(?:0|[1-9][0-9]*)[.][0-9]*[1-9])"),"DECIMAL_TYPE");
    var value=new BigDecimal(text);
    bounds(value);
    return value;
  }

  static void validate(JsonNode column) {
    var c=column.path("constraints");
    var limits=new HashMap<String,BigDecimal>();
    for (var k:LIMITS) if (c.has(k)) limits.put(k,number(c.get(k)));
    var step=limits.get("multipleOf");
    require(step==null || step.signum()>0,"DECIMAL_STEP");
    for (String lo:List.of("minimum","exclusiveMinimum")) for (String hi:List.of("maximum","exclusiveMaximum"))
      if (limits.containsKey(lo) && limits.containsKey(hi)) {
        int cmp=limits.get(lo).compareTo(limits.get(hi));
        require(cmp<0 || cmp==0 && lo.equals("minimum") && hi.equals("maximum"),"DECIMAL_BOUNDS");
      }
    var seen=new TreeSet<BigDecimal>();
    for (var x:column.path("enum")) {
      if (x.isNull()) { require(column.path("nullable").asBoolean(),"ENUM_TYPE"); continue; }
      var n=number(x);
      require(seen.add(n) && (step==null || n.remainder(step).signum()==0),"DECIMAL_ENUM");
      limits.forEach((key,v) -> {
        int cmp=n.compareTo(v);
        require(switch (key) {
          case "minimum" -> cmp>=0;
          case "maximum" -> cmp<=0;
          case "exclusiveMinimum" -> cmp>0;
          case "exclusiveMaximum" -> cmp<0;
          default -> true;
        },"DECIMAL_ENUM");
      });
    }
  }
}
