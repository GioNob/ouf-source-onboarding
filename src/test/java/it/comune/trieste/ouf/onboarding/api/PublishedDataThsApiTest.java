package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.onboarding.application.RowCsvPractice;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.OAuth2AccessToken;

class PublishedDataThsApiTest {
  @Test void absentAndFalseServeOnlyTheOriginalRoutesAndBytes() {
    var context=new ApplicationContextRunner().withUserConfiguration(PublishedDataThsApi.class,OpenDataThsApi.class)
        .withInitializer(c->c.getBeanFactory().registerSingleton("rowCsvPractice",mock(RowCsvPractice.class)))
        .withBean(ReviewTermsReader.class,()->mock(ReviewTermsReader.class))
        .withBean(ObjectMapper.class,()->new ObjectMapper())
        .withPropertyValues("ouf.authorization.ths.enabled=true","ouf.onboarding.published-data.enabled=true",
            "ouf.workflow.ths.gateway-base-url=https://gateway.example","ouf.onboarding.row-model.visibility-enabled=true",
            "ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.v2-enabled=true");
    for(var runner:List.of(context,context.withPropertyValues("ouf.onboarding.open-data.enabled=false"))) runner.run(c->{
      assertThat(c).doesNotHaveBean(OpenDataThsApi.class);
      var api=c.getBean(PublishedDataThsApi.class);
      var request=new MockHttpServletRequest("GET","/trusted-human/published-data/");
      var actor=new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of());
      request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(actor));
      request.setAttribute("ouf.permissionThsSession",true);
      var html=new String(ThsAssets.read("published-data.html"),StandardCharsets.UTF_8)
          .replace("data-enabled=\"false\"","data-enabled=\"true\"").getBytes(StandardCharsets.UTF_8);
      SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class));
      try {
        assertThat(api.page(request).getBody()).isEqualTo(html);
        assertThat(api.script(request).getBody()).isEqualTo(ThsAssets.read("published-data.js"));
        assertThat(api.css(request).getBody()).isEqualTo(ThsAssets.read("published-data.css"));
        org.springframework.test.util.ReflectionTestUtils.setField(api,"internet",true);
        assertThat(new String(api.script(request).getBody(),StandardCharsets.UTF_8))
            .contains("internetNotice(block","internetNotice(details","internetNotice(line","item.internetStopped");
      } finally { SecurityContextHolder.clearContext(); }
    });
  }

  @Test void noControllerWithoutExplicitOptIn() {
    var context=new ApplicationContextRunner().withUserConfiguration(PublishedDataThsApi.class)
        .withPropertyValues("ouf.authorization.ths.enabled=true");
    context.run(c->assertThat(c).doesNotHaveBean(PublishedDataThsApi.class));
    context.withPropertyValues("ouf.onboarding.published-data.enabled=false")
        .run(c->assertThat(c).doesNotHaveBean(PublishedDataThsApi.class));
  }

  @Test void onlySavedSelectorAndSessionCredentialReachGateway() throws Exception {
    var json=new ObjectMapper();
    var csv=mock(RowCsvPractice.class);
    var terms=mock(ReviewTermsReader.class);
    var actor=new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of());
    UUID practice=UUID.randomUUID();
    var request=new MockHttpServletRequest("GET","/trusted-human/published-data/api/rows");
    request.setParameter("practice",practice.toString());
    request.setParameter("cursor","a&b");
    request.addHeader("Authorization","Bearer ignored");
    var gateway=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    var sent=new AtomicReference<byte[]>();
    var auth=new AtomicReference<String>();
    var status=new AtomicInteger(200);
    var replacement=new AtomicReference<String>();
    var legacy=new AtomicBoolean();
    gateway.createContext("/api/udp/v1/objects/published",exchange->{
      sent.set(exchange.getRequestBody().readAllBytes());
      if (legacy.get() && json.readTree(sent.get()).has("contract")) {
        var invalid="{\"code\":\"UDP_INVALID_SEARCH_REQUEST\"}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(400,invalid.length);
        try (var stream=exchange.getResponseBody()) { stream.write(invalid); }
        return;
      }
      auth.set(exchange.getRequestMethod()+" "+exchange.getRequestHeaders().getFirst("Authorization"));
      String body=status.get()==200 ? """
          {"contract":"ouf.published-data.v1","publicationRef":"pub","visibleHash":"hash","count":1,
           "columns":[{"propertyIri":"a"},{"propertyIri":"b"}],"nextCursor":null,
           "items":[{"id":"00000000-0000-4000-8000-000000000001","values":{"a":"<b>","b":["=1",false],"x":"secret"}}]}
          """ : "private diagnostics";
      byte[] bytes=Objects.requireNonNullElse(replacement.get(),body).getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Retry-After","81");
      exchange.sendResponseHeaders(status.get(),bytes.length);
      try (var stream=exchange.getResponseBody()) { stream.write(bytes); }
    });
    gateway.start();
    try {
      var api=new PublishedDataThsApi(csv,terms,json,"http://127.0.0.1:"+gateway.getAddress().getPort());
      assertThatThrownBy(()->api.rows(request)).isInstanceOf(SecurityException.class);
      SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class));
      request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(actor));
      request.setAttribute("ouf.permissionThsSession",true);
      request.setAttribute(PermissionThsSecurity.PUBLISHED_TOKEN,new OAuth2AccessToken(
          OAuth2AccessToken.TokenType.BEARER,"human",Instant.now(),Instant.now().plusSeconds(60)));
      assertThat(api.page(request).getHeaders().getFirst("Content-Security-Policy")).contains("frame-ancestors 'none'");
      assertThat(new String(api.script(request).getBody(),StandardCharsets.UTF_8)).contains("const ThsSession");
      request.setParameter("sourceId","forged");
      assertThat(api.rows(request).getStatusCode().value()).isEqualTo(400);
      request.removeParameter("sourceId");
      when(csv.published(actor,practice)).thenThrow(new SecurityException()).thenReturn(
          new RowCsvPractice.Published("saved","kind","pub","File",Map.of("a","A","b","B","x","hidden"),json.createObjectNode(),List.of("specie")));
      assertThat(api.rows(request).getStatusCode().value()).isEqualTo(404);
      assertThat(sent.get()).isNull();
      when(terms.verify(any(),eq("Bearer human"),any())).thenAnswer(call->{
        call.<ObjectNode>getArgument(0).putObject("verifiedTerms").putObject("a").put("labelIt","Titolo");
        return true;
      }).thenReturn(false);
      var response=api.rows(request);
      assertThat(auth.get()).isEqualTo("POST Bearer human");
      assertThat(json.readTree(sent.get())).isEqualTo(json.createObjectNode().put("sourceId","saved")
          .put("practiceRef",practice.toString()).put("publicationRef","pub").put("canonicalType","kind")
          .put("pageSize",50).put("cursor","a&b"));
      assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
      String page="""
          {"contract":"ouf.published-data.v1","publicationRef":"pub","visibleHash":"hash","count":3,
           "columns":[{"propertyIri":"a"},{"propertyIri":"b"}],"nextCursor":"more","items":[{"values":{"a":"C"}}]}
          """;
      org.junit.jupiter.api.Assertions.assertAll(
          ()->{
            var first=(ObjectNode)json.readTree((byte[])response.getBody());
            String identity=first.path("identity").asText();
            assertThat(identity).isNotBlank();
            assertThat(json.readTree(first.deepCopy().without("identity").toString())).isEqualTo(json.readTree("""
                {"name":"File","columns":["Titolo","B"],"verified":[true,false],"descriptions":["",""],"linkedColumns":["specie"],"count":1,"rows":[["<b>",["=1","false"]]],"nextCursor":null}
                """));
            replacement.set(page);
            var fallback=(ObjectNode)json.readTree((byte[])api.rows(request).getBody());
            assertThat(fallback.path("identity").asText()).isEqualTo(identity);
            assertThat(fallback.path("columns")).isEqualTo(json.readTree("[\"A\",\"B\"]"));
            assertThat(fallback.path("verified")).isEqualTo(json.readTree("[false,false]"));
            assertThat(fallback.path("nextCursor").asText()).isEqualTo("more");
            for (String changed:List.of(page.replace("\"hash\"","\"new\""),
                page.replace("\"a\"","\"tmp\"").replace("\"b\"","\"a\"").replace("\"tmp\"","\"b\""),
                page.replace("\"b\"","\"x\""))) {
              replacement.set(changed);
              assertThat(((ObjectNode)json.readTree((byte[])api.rows(request).getBody())).path("identity").asText()).isNotEqualTo(identity);
            }
          },
          ()->{
            int limit=4*1024*1024;
            String full=page+" ".repeat(limit-page.getBytes(StandardCharsets.UTF_8).length);
            replacement.set(full);
            assertThat(api.rows(request).getStatusCode().value()).isEqualTo(200);
            for (String invalid:List.of("",page.substring(0,page.length()-2),full+" ")) {
              replacement.set(invalid);
              var error=api.rows(request);
              assertThat(error.getStatusCode().value()).isEqualTo(503);
              assertThat(error.getHeaders().getFirst("Retry-After")).isNotBlank();
            }
          });
      status.set(422);
      replacement.set("{\"code\":\"PUBLISHED_DATA_ROW_TOO_LARGE\"}");
      var large=api.rows(request);
      org.junit.jupiter.api.Assertions.assertAll(
          ()->assertThat(large.getStatusCode().value()).isEqualTo(422),
          ()->assertThat(large.getHeaders().getFirst("Retry-After")).isNull(),
          ()->assertThat(large.getBody().toString()).contains("PUBLISHED_DATA_ROW_TOO_LARGE"),
          ()->{
            status.set(200);
            replacement.set(page);
            when(terms.verify(any(),eq("Bearer human"),any())).thenAnswer(call->{
              call.<ObjectNode>getArgument(0).putObject("verifiedTerms").putObject("a")
                  .put("descriptionIt","d".repeat(6000)).put("labelIt","a".repeat(118)+"\uD83C\uDF33".repeat(6000));
              return true;
            });
            var body=api.rows(request).getBody();
            var projected=json.readTree((byte[])body);
            assertThat(projected.at("/descriptions/0").asText()).isEqualTo("d".repeat(239)+"…");
            assertThat(projected.at("/columns/0").asText().equals("a".repeat(118)+"\uD83C\uDF33\u2026")).isTrue();
          },
          ()->{
            status.set(200);
            int limit=4*1024*1024;
            String dense=page.replace("\"C\"","\""+"c".repeat(limit-300)+"\"");
            replacement.set(dense);
            var result=api.rows(request);
            assertThat(result.getStatusCode().value()).isEqualTo(200);
            var payload=result.getBody();
            byte[] bytes=(byte[])payload;
            assertThat(bytes.length).isLessThanOrEqualTo(limit);
            var projected=json.readTree(bytes);
            assertThat(projected.at("/columns/0").asText()).isEqualTo("A");
            assertThat(projected.at("/rows/0/0").asText().length()).isEqualTo(limit-300);
          });
      replacement.set(page.replace("\"C\"","["+"0,".repeat(1050000)+"0]"));
      var numeric=api.rows(request);
      assertThat(numeric.getStatusCode().value()).isEqualTo(200);
      assertThat(json.readTree((byte[])numeric.getBody()).at("/rows/0/0").size()).isEqualTo(1050001);
      var wide=(ObjectNode)json.readTree(page);
      wide.put("count",51);
      var columns=wide.putArray("columns");
      var fields=new LinkedHashMap<String,String>();
      var values=json.createObjectNode();
      var labels=json.createObjectNode();
      for (int i=0;i<256;i++) {
        String iri="field"+i;
        fields.put(iri,iri);
        columns.addObject().put("propertyIri",iri);
        values.put(iri,"a".repeat(220));
        labels.putObject(iri).put("labelIt","à".repeat(6000)).put("descriptionIt","d".repeat(6000));
      }
      var items=wide.putArray("items");
      for (int i=0;i<50;i++) items.addObject().set("values",values);
      when(csv.published(actor,practice)).thenReturn(
          new RowCsvPractice.Published("saved","kind","pub","File",fields,json.createObjectNode(),List.of()));
      doAnswer(call->{
        call.<ObjectNode>getArgument(0).set("verifiedTerms",labels);
        return true;
      }).when(terms).verify(any(),eq("Bearer human"),any());
      replacement.set(wide.toString());
      var result=api.rows(request);
      assertThat(result.getStatusCode().value()).isEqualTo(200);
      var bytes=(byte[])result.getBody();
      assertThat(bytes.length).isLessThanOrEqualTo(4*1024*1024);
      var projected=json.readTree(bytes);
      assertThat(projected.path("rows").size()).isEqualTo(50);
      assertThat(projected.at("/rows/49/255").asText().length()).isEqualTo(220);
      assertThat(projected.path("nextCursor").asText()).isEqualTo("more");
      request.removeParameter("cursor");
      var linked="""
          {"contract":"ouf.published-data.v2","publicationRef":"pub","visibleHash":"hash","count":1,"heldRows":8,
           "items":[{"id":"00000000-0000-4000-8000-000000000001",
           "properties":[{"node":"record","propertyIri":"a","value":"Riga"}],
           "groups":[{"path":"detail","objects":[{"id":"00000000-0000-4000-8000-000000000002",
           "properties":[{"node":"detail","propertyIri":"a","value":["Dettaglio",999999999999999999]}]}],
           "nextCursor":"GROUP"}]}],"linksRestricted":true,"nextCursor":null}
          """.replace("GROUP","a".repeat(172));
      replacement.set(linked);
      assertThat(api.rows(request).getStatusCode().value()).isEqualTo(503);
      org.springframework.test.util.ReflectionTestUtils.setField(api,"linksChoice",true);
      doReturn(new RowCsvPractice.Published("saved","kind","pub","File",Map.of("a","A"),json.createObjectNode(),
          List.of("B"),Map.of("record",Map.of("a","A"),"detail",Map.of("a","B")))).when(csv).published(actor,practice);
      var v2=json.readTree((byte[])api.rows(request).getBody());
      assertThat(json.readTree(sent.get()).path("contract").asText()).isEqualTo("ouf.published-data.v2");
      assertThat(v2.at("/rows/0/0").asText()).isEqualTo("Riga");
      assertThat(v2.at("/columns/0").asText()).isEqualTo("A");
      assertThat(v2.at("/groups/0/0/objects/0/0/0").asText()).isEqualTo("B");
      assertThat(v2.at("/groups/0/0/objects/0/0/1/1").asText()).isEqualTo("999999999999999999");
      assertThat(v2.path("linksRestricted").booleanValue()).isTrue();
      assertThat(v2.path("heldRows").intValue()).isEqualTo(8);
      assertThat(v2.toString()).doesNotContain("00000000-","propertyIri","detail","linkedColumns");
      var continuation=(ObjectNode)json.readTree(linked);
      ((ObjectNode)continuation.at("/items/0")).remove("properties");
      ((ObjectNode)continuation.at("/items/0/groups/0")).putNull("nextCursor");
      request.setParameter("groupCursor","a".repeat(172));
      replacement.set(continuation.toString());
      var extra=json.readTree((byte[])api.rows(request).getBody());
      assertThat(json.readTree(sent.get()).path("cursor").asText()).isEqualTo("a".repeat(172));
      assertThat(extra.at("/group/path")).isEqualTo(v2.at("/groups/0/0/path"));
      assertThat(extra.has("rows")).isFalse();
      assertThat(extra.get("identity")).isEqualTo(v2.get("identity"));
      request.removeParameter("groupCursor");
      var tooMany=(ObjectNode)json.readTree(linked);
      var objects=tooMany.withArray("/items/0/groups/0/objects");
      for(int i=0;i<50;i++) objects.add(((ObjectNode)objects.get(0)).deepCopy().put("id",UUID.randomUUID().toString()));
      for (String invalid:List.of(tooMany.toString(),linked.replace("detail","other"),
          linked.replace("\"count\":1","\"count\":1000001"),linked.replace("\"linksRestricted\":true","\"linksRestricted\":2"),
          linked.replace("\"node\":\"detail\"","\"node\":\"record\""),linked+" ".repeat(3*1024*1024))) {
        replacement.set(invalid);
        assertThat(api.rows(request).getStatusCode().value()).isEqualTo(503);
      }
      replacement.set(page);
      doReturn(new RowCsvPractice.Published("saved","kind","pub","File",Map.of("a","A","b","B"),
          json.createObjectNode(),List.of("B"))).when(csv).published(actor,practice);
      assertThat(json.readTree((byte[])api.rows(request).getBody()).has("linkedColumns")).isTrue();
      legacy.set(true);
      var fallbackPage=json.readTree((byte[])api.rows(request).getBody());
      assertThat(fallbackPage.at("/linkedColumns/0").asText()).isEqualTo("B");
      assertThat(json.readTree(sent.get()).has("contract")).isFalse();
      request.setParameter("groupCursor","a".repeat(172));
      assertThat(api.rows(request).getStatusCode().value()).isEqualTo(400);
      assertThat(json.readTree(sent.get()).has("contract")).isTrue();
      request.removeParameter("groupCursor");
      legacy.set(false);
      replacement.set(null);
      for (int code:List.of(400,401,403,404,409,503)) {
        status.set(code);
        var error=api.rows(request);
        assertThat(error.getStatusCode().value()).isEqualTo(code);
        assertThat(error.getBody().toString()).doesNotContain("private");
        if (code==503) assertThat(error.getHeaders().getFirst("Retry-After")).isEqualTo("81");
      }
    } finally {
      gateway.stop(0);
      SecurityContextHolder.clearContext();
    }
  }
}
