package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ReferenceBindingTest.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ReferenceDoubtsTest {
  private final Instant now=Instant.parse("2026-12-30T09:00:00Z");
  private final ObjectNode query=JSON.createObjectNode().put("contract","ReferenceDoubtsV1");
  @Test void frozenGroupOnly() {
    var page=read(PAGE);
    var expiry=ReferenceDoubts.page(query,page,now);
    var group=ReferenceDoubts.selector(page.at("/items/0"));
    assertFalse(group.has("original"));
    assertFalse(group.toString().contains("Oggetto"));
    var c=read(CHOICE);
    ReferenceDoubts.command(c);
    ReferenceDoubts.matches(group,c);
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.page(query,page,expiry));
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.page(query,page,now.minusSeconds(1)));
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.matches(group,c.deepCopy().put("expectedVersion",2)));
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.matches(group,c.deepCopy().put("groupHash",hash(c))));
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.matches(group,c.deepCopy().put("optionId",UUID.randomUUID().toString())));
    group.put("complete",false);
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.matches(group,c));
    c.putNull("optionId").put("choice","REVIEW_RULE").put("reason","WRONG_PROFILE");
    ReferenceDoubts.command(c);
    ReferenceDoubts.matches(group,c);
  }

  @Test void closedCommandAndPage() {
    for(var c:List.of(read(CHOICE).put("actor","HUMAN"),read(CHOICE).put("decisionRef",UUID.randomUUID().toString()),
        read(CHOICE).put("page",0),read(CHOICE).put("page",1000001),read(CHOICE).put("expectedVersion","1"),
        read(CHOICE).put("groupId","bad"),read(CHOICE).put("commandKey",""),read(CHOICE).put("groupHash","bad"),
        read(CHOICE).putNull("optionId"),read(CHOICE).put("reason","NO_VALID_TARGET"),read(CHOICE).put("choice","REJECT")))
      assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.command(c));
    for(String raw:List.of(CHOICE,PAGE)) {
      assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.read(raw.replaceFirst("\\{","{\"contract\":null,").getBytes(StandardCharsets.UTF_8)));
      assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.read((raw+"{}").getBytes(StandardCharsets.UTF_8)));
    }
    var c=read(CHOICE);
    c.remove("optionId");
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.command(c));
    var p=read(PAGE);
    var item=(ObjectNode)p.at("/items/0");
    item.put("rows",0);
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.page(query,p,now));
    item.put("rows",3).put("secret","no");
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.page(query,p,now));
    item.remove("secret");
    item.put("ordinal",512);
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.page(query,p,now));
    item.put("ordinal",511);
    ((ObjectNode)item.at("/candidates/1")).put("optionId",item.at("/candidates/0/optionId").textValue());
    assertThrows(IllegalArgumentException.class,()->ReferenceDoubts.page(query,p,now));
  }
}
