package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.sql.DriverManager;
import java.util.*;
import java.time.Instant;
import java.util.concurrent.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.*;
import static org.mockito.Mockito.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class RowDeliveryTest {
  private static final String I="INGESTION_RUNTIME", U="UDP";

  // Substitute only the remote, committing its receipt before the simulated lost response.
  static class Peer implements RowDelivery.Channel {
    final Map<String,ObjectNode> effects=new HashMap<>();
    int sends,lookups;
    public String fingerprint(ObjectNode body,String recipient) { return hash(JSON.valueToTree(recipient)); }
    public ObjectNode exchange(ObjectNode body,String recipient,boolean reconcile) {
      String id=body.get("eventId").asText(),key=recipient+id;
      if (reconcile) {
        lookups++;
        return effects.get(key).deepCopy().put("duplicate",true);
      }
      sends++;
      var reply=JSON.createObjectNode().put("eventId",id).put("bodyHash",hash(body))
          .put("receiptRef","receipt:"+key).put("duplicate",false);
      assertThat(effects.putIfAbsent(key,reply)).isNull();
      if (recipient.equals(U) && "source".equals(body.path("sourceId").asText())
          && body.path("sequence").asInt()==1) throw new RowDelivery.Transient(120);
      return reply;
    }
  }

  // Rebuild every exchange42 MAPPING_READ with the production SQL and wire serializer.
  private static void exchange42(JdbcClient db) throws Exception {
    var vectors=parse(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("contracts/row-qualification/withdrawals.json")));
    int checked=0;
    for(var vector:vectors.required("decisions")) {
      var expected=vector.required("body");
      if(!"MAPPING_READ".equals(expected.path("operation").asText())) continue;
      var role=JSON.readTree(expected.get("scope").asText()).required(2).asText();
      assertThat(role).isIn(I,U);
      var body=db.sql("""
          select e->>'eventId' event_id,e->>'tenant' tenant_id,e->>'sourceId' source_id,e->>'bundleRef' bundle_ref,
            null::bigint wire_sequence,e->>'sequence' sequence,e->>'version' version_id,
            (e->>'effectiveAt')::timestamptz effective_at,'AUTHORIZATION' producer,'MAPPING_READ' operation,
            ouf_onboarding.row_read_stream(e->>'bundleRef',:role) stream,e->>'authorityVersion' authority_version,
            e->>'decisionRef' decision_ref,(e->>'allowed')::boolean allowed,e->>'configRevision' config_revision,
            e->>'withdrawalHead' withdrawal_head,(e->>'freshUntil')::timestamptz fresh_until
          from (select cast(:body as jsonb) e) input
          """).param("role",role).param("body",canonical(expected)).query((r,i)->RowDelivery.control(r)).single();
      assertThat(canonical(body)).isEqualTo(canonical(expected));
      assertThat(hash(body)).isEqualTo(vector.required("bodyHash").asText());
      checked++;
    }
    assertThat(checked).isEqualTo(3);
    assertThatThrownBy(()->db.sql("select ouf_onboarding.row_read_stream('ref','client')")
        .query(String.class).single()).hasMessageContaining("ROW_READER_ROLE");
  }

  @Test void ackMustBindOriginalBytesAndIdentity() {
    var id=UUID.randomUUID();
    var body=JSON.createObjectNode().put("sequence",1);
    var ack=JSON.createObjectNode().put("bodyHash",hash(body)).put("eventId",id.toString())
        .put("receiptRef","receipt").put("duplicate",true);
    RowDelivery.verifyAck(ack,id,hash(body));
    assertThatThrownBy(()->RowDelivery.verifyAck(ack,UUID.randomUUID(),hash(body))).hasMessage("ROW_ACK");
    assertThatThrownBy(()->RowDelivery.verifyAck(ack,id,hash(body.deepCopy().put("sequence",2)))).hasMessage("ROW_ACK");
    assertThatThrownBy(()->RowDelivery.verifyAck(ack.put("extra",1),id,hash(body))).hasMessage("ROW_ACK");
    assertThatThrownBy(()->parse("{\"eventId\":".getBytes(java.nio.charset.StandardCharsets.UTF_8))).hasMessage("JSON_INVALID");
  }

  @Test void routesBindOperationOwnerAndLookup() {
    var key=new RowControlGateway.Key("tenant","source","AUTHORIZATION",U,"DECISION");
    var post=URI.create("https://example.invalid/api/internal/v1/udp/lot-control/AUTHORIZATION/decision");
    var lookup=URI.create(post+"/lookup");
    var scope="ouf.udp.lot.authorization.decision";
    RowControlGateway.validate(key,post,lookup,scope);
    assertThatThrownBy(()->RowControlGateway.validate(key,post,lookup,"ouf.udp.lot.onboarding.install")).hasMessage("ROW_ROUTE");
    assertThatThrownBy(()->RowControlGateway.validate(key,post,post,scope)).hasMessage("ROW_ROUTE");
    assertThatThrownBy(()->RowControlGateway.validate(key,post,URI.create("https://other.invalid"+lookup.getPath()),scope))
        .hasMessage("ROW_ROUTE");
  }

  @Test void foreignSignatureAndSourceAreDenied() throws Exception {
    var keys=java.security.KeyPairGenerator.getInstance("RSA");
    keys.initialize(2048);
    var issuer=keys.generateKeyPair();
    var other=keys.generateKeyPair();
    var decoder=org.springframework.security.oauth2.jwt.NimbusJwtDecoder.withPublicKey(
        (java.security.interfaces.RSAPublicKey)issuer.getPublic()).build();
    var scope="ouf.udp.lot.authorization.decision";
    var route=new RowControlGateway.Route(null,null,null,null,null,null,
        new RowControlGateway.Key("tenant","source","AUTHORIZATION",U,"DECISION"),"client",scope);
    var claims=JSON.createObjectNode().put("iss","https://example.invalid").put("aud","gateway")
        .put("azp","client").put("source_id","source").put("tenant_id","tenant").put("scope",scope)
        .put("ouf_actor_type","SERVICE").put("exp",Instant.now().plusSeconds(120).getEpochSecond());
    RowControlGateway.verifyToken(decoder.decode(signed(issuer,claims)),route,"https://example.invalid","gateway");
    assertThatThrownBy(()->decoder.decode(signed(other,claims)))
        .isInstanceOf(org.springframework.security.oauth2.jwt.JwtException.class);
    claims.put("source_id","other");
    assertThatThrownBy(()->RowControlGateway.verifyToken(decoder.decode(signed(issuer,claims)),route,
        "https://example.invalid","gateway")).hasMessage("ROW_IDENTITY");
  }

  private static String signed(java.security.KeyPair keys,ObjectNode claims) throws Exception {
    var enc=Base64.getUrlEncoder().withoutPadding();
    var data=enc.encodeToString(JSON.writeValueAsBytes(Map.of("alg","RS256")))+"."+
        enc.encodeToString(JSON.writeValueAsBytes(claims));
    var signer=java.security.Signature.getInstance("SHA256withRSA");
    signer.initSign(keys.getPrivate());
    signer.update(data.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    return data+"."+enc.encodeToString(signer.sign());
  }

  private static void renewal(JdbcClient db) throws Exception {
    var owner=mock(RowAuthority.class);
    var human=new PrincipalContext("operator","fixture",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of());
    var service=new RowDeliveryRecovery(db,Optional.of(owner));
    var event=db.sql("select event_id from ouf_onboarding.row_delivery_incident where recipient='UDP' and resolved_at is null")
        .query(UUID.class).single();
    assertThatThrownBy(()->service.renew(human,event,U,0,"approval","restored")).isInstanceOf(SecurityException.class);
    when(owner.recovery(human,"source",event,U,0,"approval","restored")).thenReturn(true);
    var start=new CountDownLatch(1);
    Callable<Boolean> command=()->{
      start.await();
      try { return service.renew(human,event,U,0,"approval","restored")==1; }
      catch (IllegalStateException stale) { assertThat(stale).hasMessage("ROW_STALE"); return false; }
    };
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var first=pool.submit(command);
      var second=pool.submit(command);
      start.countDown();
      assertThat(List.of(first.get(),second.get())).containsExactlyInAnyOrder(true,false);
    }
    assertThat(db.sql("select cumulative_attempts from ouf_onboarding.row_delivery_session where event_id=:id")
        .param("id",event).query(Long.class).single()).isEqualTo(128L);
    assertThat(db.sql("select count(*) from ouf_onboarding.row_delivery_incident where resolved_at is null")
        .query(Integer.class).single()).isEqualTo(2);
    assertThatThrownBy(()->service.renew(human,event,U,0,"approval","restored")).hasMessage("ROW_STALE");
  }

  private void insert(JdbcClient db,int sequence) {
    db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,
          operation,stream,sequence,version_id,allowed,effective_at)
        values(gen_random_uuid(),'fixture','source',:ref,'ONBOARDING','WITHDRAW','WITHDRAW',:seq,
          gen_random_uuid(),false,clock_timestamp())
        """).param("seq",sequence).param("ref","bundle:"+sequence).update();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void independentAcksGapRestartAndDurableExhaustion(boolean loseResponse) throws Exception {
    var url=System.getenv("OUF_ONB_DB_URL");
    var user=System.getenv("OUF_ONB_DB_USER");
    var password=System.getenv("OUF_ONB_DB_PASSWORD");
    String name="ouf_delivery_"+UUID.randomUUID().toString().replace("-","");
    var base=URI.create(url.substring(5));
    var isolated="jdbc:"+new URI(base.getScheme(),base.getUserInfo(),base.getHost(),base.getPort(),"/"+name,base.getQuery(),null);
    try(var conn=DriverManager.getConnection(url,user,password);var sql=conn.createStatement()) {
      sql.execute("create database "+name);
      try {
        Flyway.configure().dataSource(isolated,user,password).schemas("ouf_onboarding")
            .defaultSchema("ouf_onboarding").load().migrate();
        var db=JdbcClient.create(new DriverManagerDataSource(isolated,user,password));
        exchange42(db);
        var peer=new Peer();
        var queue=new RowDelivery(db);
        insert(db,2);
        assertThat(queue.step(I,peer)).isFalse();
        insert(db,1);
        assertThat(queue.step(I,peer)).isTrue();
        assertThat(queue.step(U,peer)).isTrue();
        assertThat(queue.step(I,peer)).isTrue();
        assertThat(queue.step(I,peer)).isFalse();
        assertThat(queue.step(U,peer)).isFalse();
        var completed="select count(*) from ouf_onboarding.row_control_status where complete";
        assertThat(db.sql(completed).query(Integer.class).single()).isZero();
        assertThat(db.sql("""
            update ouf_onboarding.row_control_delivery set due_at=clock_timestamp()
            where state='PAUSED' and due_at>=first_at+interval '120 seconds'
            """).update()).isOne();
        var restart=new RowDelivery(db);
        assertThat(restart.step(U,peer)).isTrue();
        assertThat(restart.step(U,peer)).isTrue();
        assertThat(peer.lookups).isOne();
        assertThat(peer.sends).isEqualTo(4);
        assertThat(db.sql(completed).query(Integer.class).single()).isEqualTo(2);
        insert(db,3);
        db.sql("""
            update ouf_onboarding.row_control_delivery set state='SENDING',fence=gen_random_uuid(),
              attempts=case when recipient='UDP' then 128 else 5 end,
              first_at=clock_timestamp()-interval '25 hours',due_at=clock_timestamp()-interval '1 second'
            where state='READY'
            """).update();
        neverEndingRevocation(db,loseResponse);
        db.sql("""
            insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,
              operation,stream,sequence,version_id,allowed,effective_at)
            values(gen_random_uuid(),'fixture','independent','other','ONBOARDING','WITHDRAW','WITHDRAW',1,
              gen_random_uuid(),false,clock_timestamp())
            """).update();
        var stale=new Peer() {
          @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean reconcile) {
            var result=super.exchange(body,recipient,reconcile);
            if (reconcile) return result;
            db.sql("""
                update ouf_onboarding.row_control_delivery set due_at=clock_timestamp()-interval '1 second'
                where event_id=:event and recipient=:r
                """).param("event",UUID.fromString(body.required("eventId").asText())).param("r",recipient).update();
            return result;
          }
        };
        assertThat(restart.step(I,stale)).isTrue();
        assertThat(db.sql(completed).query(Integer.class).single()).isEqualTo(3);
        assertThat(new RowDelivery(db).step(I,stale)).isTrue();
        assertThat(stale.sends).isOne();
        assertThat(stale.lookups).isOne();
        assertThat(db.sql("""
            select state from ouf_onboarding.row_control_delivery d join ouf_onboarding.row_control_event e using(event_id)
            where e.source_id='independent' and d.recipient='INGESTION_RUNTIME'
            """).query(String.class).single()).isEqualTo("ACK");
        var beforeCommit=new Peer() {
          ObjectNode original;
          @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean reconcile) {
            if (original==null) {
              assertThat(reconcile).isFalse();
              original=body.deepCopy();
              throw new RowDelivery.Transient(0);
            }
            assertThat(body).isEqualTo(original);
            if (reconcile) {
              lookups++;
              return JSON.createObjectNode().put("status","ABSENT")
                  .put("eventId",body.required("eventId").asText()).put("bodyHash",hash(body));
            }
            assertThat(lookups).isOne();
            return super.exchange(body,recipient,false);
          }
        };
        assertThat(restart.step(U,beforeCommit)).isTrue();
        assertThat(beforeCommit.effects).isEmpty();
        assertThat(db.sql("""
            update ouf_onboarding.row_control_delivery set due_at=clock_timestamp()
            where recipient='UDP' and state='PAUSED' and attempts=1
            """).update()).isOne();
        assertThat(new RowDelivery(db).step(U,beforeCommit)).isTrue();
        assertThat(beforeCommit.effects).hasSize(1);
        assertThat(db.sql(completed).query(Integer.class).single()).isEqualTo(4);
        assertThat(restart.step(U,beforeCommit)).isFalse();
        revocation(db);
        // The state left by the previous version, for the human recovery tested below.
        db.sql("""
            update ouf_onboarding.row_control_delivery d set state='EXHAUSTED',reason='BUDGET',attempts=128,
              ack_at=null,receipt_ref=null,duplicate=null
            from ouf_onboarding.row_control_event e where e.event_id=d.event_id and e.sequence=3 and e.source_id='source'
            """).update();
        renewal(db);
      } finally { sql.execute("drop database "+name+" with (force)"); }
    }
  }

  // Beyond 24 hours and 128 attempts, across restarts, with every kind of failure, next to a healthy recipient.
  private static void neverEndingRevocation(JdbcClient db,boolean loseResponse) {
    var failures=new ArrayDeque<RuntimeException>(List.of(new SecurityException(),new IllegalArgumentException("ROW_RESPONSE"),
        new IllegalStateException("ROW_UNVERIFIED"),new org.springframework.security.oauth2.jwt.JwtException("expired"),
        new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null)));
    var known=new HashSet<String>();
    var sends=new ArrayList<String>();
    var routes=new int[1];
    var lost=new boolean[1];
    var recovered=new ArrayList<String>();
    var peer=new RowDelivery.Channel() {
      public String fingerprint(ObjectNode body,String recipient) { return hash(JSON.valueToTree(recipient+routes[0]++)); }
      public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
        if(recipient.equals(U) && !failures.isEmpty()) throw failures.poll();
        String id=body.get("eventId").asText();
        var reply=JSON.createObjectNode().put("eventId",id).put("bodyHash",hash(body));
        if(lookup && !known.contains(recipient+id)) return reply.put("status","ABSENT");
        if(!lookup) { sends.add(recipient); known.add(recipient+id); }
        if(loseResponse && recipient.equals(U) && !lookup && !lost[0]) {
          lost[0]=true;
          throw new RowDelivery.Transient(60);
        }
        if(lookup) recovered.add(recipient+id);
        return reply.put("receiptRef","receipt").put("duplicate",lookup);
      }
    };
    assertThat(new RowDelivery(db).step(I,peer)).isTrue();
    assertThat(sends).containsExactly(I);
    while(!failures.isEmpty()) {
      assertThat(new RowDelivery(db).step(U,peer)).isTrue();
      var row=db.sql("""
          select d.*,due_at between clock_timestamp()+interval '4 minutes' and clock_timestamp()+interval '15 minutes' later
          from ouf_onboarding.row_control_delivery d where recipient='UDP' and state='PAUSED'
          """).query().singleRow();
      assertThat(row).containsEntry("attempts",128).containsEntry("later",true);
      assertThat(row.get("reason")).isNotNull();
      assertThat(new RowDelivery(db).step(U,peer)).isFalse();
      db.sql("update ouf_onboarding.row_control_delivery set due_at=clock_timestamp() where state='PAUSED'").update();
    }
    String open="select count(*) from ouf_onboarding.row_delivery_incident where resolved_at is null";
    assertThat(db.sql(open).query(Integer.class).single()).isOne();
    // Stopped by the previous version: the first instance of this one takes it up again.
    db.sql("update ouf_onboarding.row_control_delivery set state='BLOCKED',reason='RECONCILIATION_REQUIRED' where state='PAUSED'").update();
    assertThat(new RowDelivery(db).step(U,peer)).isTrue();
    assertThat(sends).containsExactly(I,U);
    if(loseResponse) {
      assertThat(lost[0]).isTrue();
      assertThat(db.sql(open).query(Integer.class).single()).isOne();
      assertThat(db.sql("""
          update ouf_onboarding.row_control_delivery set due_at=clock_timestamp() where state='PAUSED' and recipient='UDP'
          """).update()).isOne();
      var restarted=new RowDelivery(db);
      assertThat(restarted.step(U,peer)).isTrue();
      assertThat(restarted.step(U,peer)).isFalse();
      assertThat(recovered).hasSize(1);
      assertThat(known).contains(recovered.getFirst()).hasSize(2);
      assertThat(sends).containsExactly(I,U);
    }
    assertThat(db.sql(open).query(Integer.class).single()).isZero();
    db.sql("delete from ouf_onboarding.row_delivery_incident").update();
  }

  private static void revocation(JdbcClient db) {
    var owner=mock(RowAuthority.class);
    // As in production (Spring's mapper), policy bundles carry java.time values.
    var policyJson=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    var registry=new AuthorizationPolicyRegistry(db,policyJson,new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(policyJson));
    org.springframework.test.util.ReflectionTestUtils.setField(registry,"rowOwner",owner);
    org.springframework.test.util.ReflectionTestUtils.setField(registry,"ingestionClient","reader-i");
    org.springframework.test.util.ReflectionTestUtils.setField(registry,"udpClient","reader-u");
    registry.publishAndActivate(new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(
        "test",1,Instant.now(),List.of(),List.of()),"test");
    db.sql("""
        insert into ouf_onboarding.source(source_id,name,source_kind,acquisition_mode,owner_ref)
          values('two','two','INTERNAL_MANAGED','MANAGED','test')
        """).update();
    db.sql("insert into ouf_onboarding.row_control_limits values('fixture','two',20,4,48)").update();
    for (int n:List.of(1,2)) {
      var version=UUID.randomUUID();
      var publication=UUID.randomUUID();
      var challenge=UUID.randomUUID();
      var cfg="sha256:"+String.valueOf(n).repeat(64);
      var ref="bundle-two-"+n;
      db.sql("""
          insert into ouf_onboarding.onboarding_version(onboarding_version_id,source_id,version,state,configuration_hash,frozen_at)
          values(:v,'two',:n,:state,:h,clock_timestamp())
          """).param("n",n).param("state",n==1?"SUPERSEDED":"ACTIVE").param("v",version).param("h",cfg).update();
      db.sql("""
          insert into ouf_onboarding.published_configuration(publication_id,source_id,onboarding_version_id,bundle_version,
            bundle,checksum,active,effective_from)
          values(:p,'two',:v,:n,jsonb_build_object('configurationHash',cast(:h as text)),:h,:active,clock_timestamp())
          """).param("n",n).param("p",publication).param("v",version).param("h",cfg).param("active",n==2).update();
      db.sql("""
          insert into ouf_onboarding.approval_challenge(challenge_id,onboarding_version_id,source_id,configuration_hash,
            status,expires_at,confirmed_at) values(:c,:v,'two',:h,'CONFIRMED',now()+interval '1 hour',now())
          """).param("c",challenge).param("v",version).param("h",cfg).update();
      db.sql("""
          insert into ouf_onboarding.managed_onboarding_review(tenant_id,subject_id,command_key,request_hash,source_id,
            onboarding_version_id,challenge_id,configuration_hash)
          values('fixture','operator',:ref,:h,'two',:v,:c,:h)
          """).param("ref",ref).param("c",challenge).param("v",version).param("h",cfg).update();
      db.sql("""
          insert into ouf_onboarding.row_mapping_check values(:c,0,:h,:body,:p)
          """).param("c",challenge).param("p",publication).param("h",cfg)
          .param("body","""
            {"attestations":[{"consumer":"UDP","expiresAt":"2099-01-01T00:00:00Z"},
              {"consumer":"INGESTION_RUNTIME","expiresAt":"2099-01-01T00:00:00Z"}]}
            """).update();
      db.sql("""
          insert into ouf_onboarding.row_mapping_bundle(bundle_ref,publication_id,tenant_id,source_id,analysis_id,
            bundle_hash,receipt_ref,artifact,approved_model,manifest)
          values(:ref,:p,'fixture','two',gen_random_uuid(),:h,'test',:body,'{}','{}')
          """).param("ref",ref).param("p",publication).param("h",cfg)
          .param("body",canonical(JSON.createObjectNode().put("configRevision",3).put("configurationHash",cfg))).update();
      for (String principal:List.of("reader-i","reader-u")) {
        UUID id=UUID.randomUUID();
        db.sql("""
            insert into ouf_authorization.authorization_decision_audit values(:id,'read','test',1,'fixture','subject',:r,
              'ouf.onboarding.configuration.read','READ',true,'ALLOW','test',now())
            """).param("id",id).param("r",principal).update();
        db.sql("""
            insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,
              stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,grant_ref,grant_revision)
            values(:id,'fixture','two',:ref,'AUTHORIZATION','MAPPING_READ',
              ouf_onboarding.row_read_stream(:ref,:role),
              1,:v,1,'read',true,clock_timestamp(),clock_timestamp()+interval '2 hours','grant',1)
            """).param("id",id).param("ref",ref).param("v",version).param("role",principal.equals("reader-i")?I:U).update();
      }
    }
    db.sql("""
        update ouf_onboarding.row_control_delivery d set due_at=clock_timestamp()+interval '3 hours'
        from ouf_onboarding.row_control_event e where d.event_id=e.event_id and e.source_id='two' and d.recipient='UDP'
          and (e.bundle_ref<>'bundle-two-2' or e.stream<>ouf_onboarding.row_read_stream(e.bundle_ref,'INGESTION_RUNTIME'))
        """).update();
    var uncertain=new Peer() {
      @Override public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
        var ack=super.exchange(body,recipient,lookup);
        if (!lookup && body.get("allowed").booleanValue()) throw new RowDelivery.Transient(7200);
        return ack;
      }
    };
    assertThat(new RowDelivery(db).step(U,uncertain)).isTrue();
    assertThat(uncertain.effects).hasSize(1);
    var sender=new PrincipalContext("sender","fixture",PrincipalContext.ActorType.SERVICE,"iam","acr","issuer","audience",Set.of());
    var event=new RowAuthority.Revocation(UUID.randomUUID(),"grant","fixture","two","reader-i",2,Instant.now());
    assertThatThrownBy(()->registry.revokeMapping(sender,event)).isInstanceOf(SecurityException.class);
    when(owner.revoked(sender,event)).thenReturn(true);
    registry.revokeMapping(sender,event);
    registry.revokeMapping(sender,event);
    assertThat(db.sql("select count(*) from ouf_onboarding.row_control_event where source_id='two' and not allowed")
        .query(Integer.class).single()).isEqualTo(2);
    for (int i=0;i<2;i++) assertThat(new RowDelivery(db).step(U,uncertain)).isTrue();
    assertThat(new RowDelivery(db).step(U,uncertain)).isFalse();
    assertThat(db.sql("""
        update ouf_onboarding.row_control_delivery set due_at=clock_timestamp() where recipient='UDP'
          and state='PAUSED' and due_at>=first_at+interval '2 hours'
        """).update()).isOne();
    assertThat(new RowDelivery(db).step(U,uncertain)).isTrue();
    assertThat(uncertain.lookups).isOne();
    assertThat(uncertain.sends).isEqualTo(3);
    assertThat(db.sql("""
        select count(*) from ouf_onboarding.row_control_delivery d join ouf_onboarding.row_control_event e using(event_id)
        where e.source_id='two' and e.allowed and d.recovered and d.state='ACK' and d.recipient='UDP'
        """).query(Integer.class).single()).isOne();
    // Both vetoes precede untouched or stale positives. Exact ABSENT is retained separately from ACK.
    var peer=new Peer() {
      public ObjectNode exchange(ObjectNode body,String recipient,boolean lookup) {
        assertThat(body.size()).isEqualTo(16);
        assertThat(body.get("configRevision").asInt()).isEqualTo(3);
        assertThat(body.get("withdrawalHead").asLong()).isZero();
        if (lookup) {
          lookups++;
          return JSON.createObjectNode().put("status","ABSENT").put("eventId",body.get("eventId").asText()).put("bodyHash",hash(body));
        }
        if (sends<2) assertThat(body.get("allowed").booleanValue()).isFalse();
        if (body.get("allowed").booleanValue()) assertThat(body.get("scope").asText()).contains("UDP");
        return super.exchange(body,recipient,false);
      }
    };
    for (int i=0;i<6;i++) assertThat(new RowDelivery(db).step(I,peer)).isTrue();
    assertThat(peer.lookups).isEqualTo(3);
    assertThat(peer.sends).isEqualTo(3);
    assertThat(db.sql("select count(*) from ouf_onboarding.row_control_delivery where absent_at is not null and ack_at is null")
        .query(Integer.class).single()).isEqualTo(3);
    db.sql("update ouf_onboarding.row_control_limits set capacity=5,reserve=2 where source_id='two'").update();
    assertThatThrownBy(()->db.sql("select ouf_onboarding.row_admit('fixture','two',1)").query().singleRow())
        .isInstanceOf(org.springframework.dao.DataAccessException.class);
  }
}
