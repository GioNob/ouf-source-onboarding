package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ReferenceBindingTest.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.test.util.ReflectionTestUtils;

/** Same PostgreSQL harness as the CSV review. Remote owners only are simulated. */
class ReferencePostgresTest extends RowCsvPracticeFixture {
  @org.junit.jupiter.api.AfterEach void resetExecution() {
    ReflectionTestUtils.setField(csv,"execution",configured);
  }

  @Test void correctionReplayAndLostReceiptAcrossWorkers() throws Exception {
    var p=new Practice(6);
    p.propose();
    p.pages();
    p.attest();
    p.prepare();
    var actor=new PrincipalContext("author",p.tenant,PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",
        p.user.scopes(),new PrincipalContext.IdentityClaims(Set.of(),"acr",Set.of(),Instant.now()));
    var human=new CsvHuman.Reviewer(actor,"ths",Instant.now().plusSeconds(120));
    var signer=mock(CsvHumanDelegation.class);
    var review=new ReferenceReview(db,tx,csv,channel,signer,null);
    var practice=p.scope.practiceRef();
    var def=read(DEF);
    def.set("domain",p.basis.at("/plan/roots/record"));
    var spec=(ObjectNode)read(EVENT).at("/binding/spec");
    spec.put("definitionHash",hash(def));
    ((ObjectNode)spec.at("/components/0")).set("from",p.basis.at("/plan/leaves/1/target/propertyIri"));
    db.sql("insert into ouf_onboarding.csv_reference_template(tenant_id,template_id,spec) values(?,?,cast(? as jsonb))")
        .param(p.tenant).param(UUID.randomUUID()).param(canonical(spec)).update();
    var event=new AtomicReference<ObjectNode>();
    when(channel.reference(eq(p.tenant),eq(p.id),anyString(),any(),anyBoolean(),any(),any())).thenAnswer(call->{
      ObjectNode body=call.getArgument(3);
      String op=call.getArgument(2);
      if(op.equals(RowControlGateway.DEFINITION)) return JSON.createObjectNode().put("definitionHash",hash(def)).set("definition",def);
      if(op.equals(RowControlGateway.PREVIEW)) {
        var result=JSON.createObjectNode().put("snapshotHash",hash(def));
        var effects=result.putArray("effects");
        for(var sample:body.get("samples")) {
          var tokens=effects.addObject().put("row",sample.get("row").intValue()).putArray("effects");
          for(String ignored:sample.at("/values/0").asText().split(java.util.regex.Pattern.quote(body.at("/binding/spec/separator").asText()),-1))
            tokens.add("OPEN");
        }
        return result;
      }
      if(!(boolean)call.getArgument(4)) {
        assertTrue(call.<java.util.function.BooleanSupplier>getArgument(5).getAsBoolean());
        assertTrue(event.compareAndSet(null,body));
        throw new RowDelivery.Transient(7200,503);
      }
      assertEquals(ReferenceDelivery.lookup(event.get()),body);
      var receipt=JSON.createObjectNode().put("eventId",body.get("eventId").asText()).put("bodyHash",body.get("bodyHash").asText())
          .put("duplicate",true).put("applied",true).put("receiptRef",UUID.randomUUID().toString());
      receipt.putObject("state").put("ruleId",event.get().at("/binding/ruleId").asText()).put("version",1)
          .putNull("activeVersion").put("status","WAITING_TARGET").putNull("code");
      return receipt;
    });
    assertThrows(SecurityException.class,()->review.defaults(p.user,practice));
    var b=review.defaults(actor,practice).getFirst();
    assertEquals("PROPOSED",review.list(human,practice).at("/items/0/state").asText());
    var first=review.preview(human,practice,raw(b));
    assertEquals("Ombra 0",first.at("/examples/0/values/0").asText());
    var c=JSON.createObjectNode().put("commandKey",UUID.randomUUID().toString()).put("decision","CONFIRM")
        .put("expectedVersion",first.get("expectedVersion").intValue()).put("revision",b.get("revision").intValue())
        .put("ruleId",b.get("ruleId").asText()).put("previewHash",first.get("previewHash").asText());
    b.withObject("/spec").put("separator","|");
    var corrected=review.preview(human,practice,raw(b));
    assertThrows(IllegalArgumentException.class,()->review.decide(human,practice,raw(c)));
    c.set("previewHash",corrected.get("previewHash"));
    var approved=review.decide(human,practice,raw(c));
    assertEquals("APPROVED",approved.get("state").asText());
    assertEquals(approved,review.decide(human,practice,raw(c)));
    assertThrows(IllegalArgumentException.class,()->review.decide(human,practice,raw(c.put("decision","REVOKE"))));
    var ref=UUID.fromString(approved.get("decisionRef").asText());
    new ReferenceDelivery(db,channel,signer,csv).drain();
    assertNotNull(event.get());
    assertFalse(canonical(event.get()).contains("Ombra"));
    assertEquals(1,db.sql("""
        update ouf_onboarding.csv_reference_delivery set due=clock_timestamp(),created_at=clock_timestamp()-interval '4 hours'
        where decision_ref=? and lookup_required and state='WAITING' and due>clock_timestamp()+interval '119 minutes'
        """).param(ref).update());
    new ReferenceDelivery(db,channel,signer,csv).drain();
    assertEquals("DELIVERED",review.list(human,practice).at("/items/0/state").asText());
    assertEquals(1,db.sql("""
        select count(*) from ouf_onboarding.csv_reference_delivery join ouf_onboarding.csv_reference_decision using(decision_ref)
        where tenant_id=?
        """).param(p.tenant).query(Integer.class).single());
  }

  private static byte[] raw(ObjectNode doc) { return canonical(doc).getBytes(StandardCharsets.UTF_8); }
}
