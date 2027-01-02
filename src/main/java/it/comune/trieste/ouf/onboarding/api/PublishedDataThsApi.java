package it.comune.trieste.ouf.onboarding.api;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.application.RowCsvPractice;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/trusted-human/published-data")
@ConditionalOnProperty(name={"ouf.onboarding.published-data.enabled","ouf.authorization.ths.enabled"},havingValue="true")
public class PublishedDataThsApi {
  private static final int PAGE_SIZE=50, MAX_CURSOR=4096, MAX_BYTES=4*1024*1024;
  @Value("${ouf.onboarding.row-model.links-choice:false}") private boolean linksChoice;
  @Value("${ouf.onboarding.row-model.visibility-enabled:false}") private boolean visibility;
  @Value("${ouf.onboarding.open-data.enabled:false}") private boolean internet;
  @Value("${ouf.onboarding.open-data.object-url-enabled:false}") private boolean objectUrl;
  private static final String V2="ouf.published-data.v2";
  private static final String ROW_TOO_LARGE="PUBLISHED_DATA_ROW_TOO_LARGE";
  private final RowCsvPractice csv;
  private final ReviewTermsReader terms;
  private final ObjectMapper json;
  private final URI owner;
  private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
      .followRedirects(HttpClient.Redirect.NEVER).build();

  PublishedDataThsApi(RowCsvPractice csv,ReviewTermsReader terms,ObjectMapper json,
      @Value("${ouf.workflow.ths.gateway-base-url}") String gateway) {
    this.csv=csv;
    this.terms=terms;
    this.json=json;
    owner=WorkflowThsApi.gatewayOrigin(gateway).resolve("/api/udp/v1/objects/published");
  }

  @GetMapping("/") ResponseEntity<byte[]> page(HttpServletRequest request) throws IOException {
    SourceApiThs.principal(request);
    var asset=ResolutionThsApi.asset("published-data.html",MediaType.TEXT_HTML);
    if(!visibility) return asset;
    var html=new String(asset.getBody(),java.nio.charset.StandardCharsets.UTF_8);
    if(internet) html=html.replace("<section id=\"visibility\"",new String(ThsAssets.read("open-data.html"),
        java.nio.charset.StandardCharsets.UTF_8)+"<section id=\"visibility\"");
    return ResponseEntity.ok().headers(asset.getHeaders()).body(html.replace("data-enabled=\"false\"","data-enabled=\"true\"")
        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }
  @GetMapping("/review.js") ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    SourceApiThs.principal(request);
    return asset("js",MediaType.valueOf("text/javascript"));
  }
  @GetMapping("/review.css") ResponseEntity<byte[]> css(HttpServletRequest request) throws IOException {
    SourceApiThs.principal(request);
    return asset("css",MediaType.valueOf("text/css"));
  }
  private ResponseEntity<byte[]> asset(String extension,MediaType type) throws IOException {
    var base=ResolutionThsApi.asset("published-data."+extension,type);
    if(!internet || !visibility) return base;
    var bytes=new ByteArrayOutputStream();
    if(extension.equals("js")) {
      // Only the opted-in response has hooks into the visibility controls. Keep the shared asset intact.
      var script=new String(base.getBody(),java.nio.charset.StandardCharsets.UTF_8)
          .replace("const block=child(panel,'section');","const block=child(panel,'section'); if(!card.confirm) internetNotice(block,'open');")
          .replace("if (closing.length) {","if (closing.length) { internetNotice(details,'close');")
          .replace("const line=child(panel,'p');","const line=child(panel,'p'); if(item.toDecide) internetNotice(line,'rows',item.toDecide); if(item.internetStopped) internetNotice(line,'stopped');");
      bytes.write(script.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    } else bytes.write(base.getBody());
    bytes.write('\n');
    if(extension.equals("js")) bytes.write(';');
    bytes.write(ThsAssets.openData(extension,objectUrl));
    return ResponseEntity.ok().headers(base.getHeaders()).body(bytes.toByteArray());
  }

  @GetMapping("/api/rows") ResponseEntity<?> rows(HttpServletRequest request) {
    var actor=SourceApiThs.principal(request);
    if (!(request.getAttribute(PermissionThsSecurity.PUBLISHED_TOKEN) instanceof OAuth2AccessToken token))
      return error(403,"");
    String id=request.getParameter("practice"),cursor=request.getParameter("cursor");
    String group=request.getParameter("groupCursor"),version=request.getParameter("version");
    boolean continuation=group!=null;
    if (continuation && (cursor!=null || version!=null) || version!=null && (!"2".equals(version) || cursor==null))
      return error(400,"");
    if (continuation) cursor=group;
    boolean v2=linksChoice && (cursor==null || continuation || version!=null);
    if (v2 && cursor!=null && !cursor.matches("[A-Za-z0-9_-]{107,256}")) return error(400,"");
    if (id==null || !id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        || request.getParameterMap().values().stream().anyMatch(values->values.length!=1)
        || !(linksChoice?Set.of("practice","cursor","version","groupCursor"):Set.of("practice","cursor")).containsAll(request.getParameterMap().keySet())
        || cursor!=null && (cursor.isBlank() || cursor.length()>MAX_CURSOR)) return error(400,"");
    var selected=cursor;
    return OwnerWindow.csv(request).call(()->rows(actor,token,id,selected,continuation,version,v2));
  }

  private ResponseEntity<?> rows(it.comune.trieste.ouf.authorization.PrincipalContext actor,OAuth2AccessToken token,
      String id,String cursor,boolean continuation,String version,boolean v2) {
    RowCsvPractice.Published saved;
    try {
      saved=csv.published(actor,UUID.fromString(id));
    } catch (SecurityException denied) {
      return error(404,"");
    } catch (DomainFailure unavailable) {
      return publicationFailure(unavailable);
    }
    var query=json.createObjectNode().put("sourceId",saved.sourceId()).put("canonicalType",saved.canonicalType())
        .put("publicationRef",saved.publicationRef()).put("practiceRef",id).put("pageSize",PAGE_SIZE);
    if (cursor!=null) query.put("cursor",cursor);
    String authorization="Bearer "+token.getTokenValue();
    if (v2) query.put("contract",V2);
    try {
      var bytes=new ByteArrayOutputStream();
      var response=fetch(query,authorization,bytes);
      // Old UDP has a closed v1 request. Never downgrade a continuation or a denial.
      if (v2 && cursor==null && response.statusCode()==400 &&
          legacyRequest(bytes)) {
        query.remove("contract");
        v2=false;
        bytes.reset();
        response=fetch(query,authorization,bytes);
      }
      if (response.statusCode()!=200 && response.statusCode()!=422)
        return error(response.statusCode(),response.headers().firstValue("Retry-After").orElse(""));
      var data=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
          .<JsonNode>readValue(bytes.toByteArray());
      if (response.statusCode()==422)
        return error(ROW_TOO_LARGE.equals(data.path("code").textValue())?422:503,"");
      var wait=new ThsRetryAfter();
      byte[] body;
      if (v2 && V2.equals(data.path("contract").textValue())) {
        if (bytes.size()>3*1024*1024) return error(503,"");
        var card=json.createObjectNode().put("csvPractice",true);
        card.set("configuration",saved.configuration());
        terms.verify(card,authorization,wait);
        // UDP receives the same token and opens the links with these same scopes.
        body=new PublishedLinks(json,saved,card.path("verifiedTerms"),
            actor.scopes()).project(data,continuation,MAX_BYTES);
      } else {
        if (continuation || version!=null) return error(409,"");
        body=project(saved,data,authorization,wait);
      }
      try {
        var current=csv.published(actor,UUID.fromString(id));
        if (!saved.publicationRef().equals(current.publicationRef())) return error(409,"");
      } catch (SecurityException denied) {
        return error(404,"");
      } catch (DomainFailure unavailable) {
        return publicationFailure(unavailable);
      }
      return wait.apply(ResponseEntity.ok()).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(body);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      return error(503,"");
    } catch (IOException | NoSuchAlgorithmException | RuntimeException invalid) {
      return error(503,"");
    }
  }

  private boolean legacyRequest(ByteArrayOutputStream bytes) {
    try {
      JsonNode body=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readValue(bytes.toByteArray());
      return body!=null && "UDP_INVALID_SEARCH_REQUEST".equals(body.path("code").textValue());
    } catch (IOException invalid) {
      return false;
    }
  }

  private HttpResponse<Void> fetch(ObjectNode query,String authorization,ByteArrayOutputStream bytes)
      throws IOException,InterruptedException {
    var post=HttpRequest.newBuilder(owner).timeout(OwnerWindow.udpRead())
        .header("Content-Type","application/json").header("Accept","application/json")
        .header("Authorization",authorization).POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(query))).build();
    return http.send(post,info->HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk->chunk.ifPresent(part->{
      if (part.length>MAX_BYTES-bytes.size()) throw new IllegalStateException();
      bytes.writeBytes(part);
    })));
  }

  // Only UDP's ordered column set can select labels or values for this response.
  private byte[] project(RowCsvPractice.Published saved,JsonNode data,String authorization,ThsRetryAfter wait)
      throws IOException, NoSuchAlgorithmException {
    var count=data.path("count");
    var next=data.path("nextCursor");
    if (!"ouf.published-data.v1".equals(data.path("contract").textValue())
        || !saved.publicationRef().equals(data.path("publicationRef").textValue())
        || !data.path("visibleHash").isTextual() || data.path("visibleHash").asText().isBlank()
        || !count.isIntegralNumber() || !count.canConvertToLong()
        || !data.path("columns").isArray() || !data.path("items").isArray()
        || data.get("items").size()>PAGE_SIZE || count.longValue()<data.get("items").size()
        || !next.isNull() && (!next.isTextual() || next.asText().isBlank() || next.asText().length()>MAX_CURSOR))
      throw new IllegalArgumentException();
    var card=json.createObjectNode().put("csvPractice",true);
    card.set("configuration",saved.configuration());
    terms.verify(card,authorization,wait);
    var out=json.createObjectNode().put("name",saved.name()).put("count",count.longValue());
    out.set("nextCursor",next);
    var columns=out.putArray("columns");
    var verified=out.putArray("verified");
    var descriptions=out.putArray("descriptions");
    var keys=new LinkedHashSet<String>();
    for (var column:data.get("columns")) {
      String iri=column.required("propertyIri").textValue();
      if (!keys.add(iri) || !saved.fields().containsKey(iri)) throw new IllegalArgumentException();
      var term=card.path("verifiedTerms").path(iri);
      String label=term.path("labelIt").asText("");
      columns.add(shorten(label.isBlank()?saved.fields().get(iri):label,120));
      descriptions.add(shorten((PublishedReviewTerms.caption(term)+" "+term.path("descriptionIt").asText("")).strip(),240));
      verified.add(!label.isBlank());
    }
    var linked=out.putArray("linkedColumns");
    saved.linkedColumns().forEach(field->linked.add(shorten(field,120)));
    // Keep the generation and ordered property IRIs opaque to the browser.
    byte[] identity=json.writeValueAsBytes(List.of(saved.publicationRef(),data.get("visibleHash").textValue(),keys));
    out.put("identity",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity)));
    projectRows(out,data,keys,false);
    byte[] body=encode(out);
    if (body.length<=MAX_BYTES) return body;

    // Keep every row and the UDP cursor together. Only the headings are optional.
    out.remove("descriptions");
    columns.removeAll();
    verified.removeAll();
    for (var iri:keys) {
      columns.add(shorten(saved.fields().get(iri),48));
      verified.add(false);
    }
    projectRows(out,data,keys,true);
    body=encode(out);
    if (body.length>MAX_BYTES) throw new IllegalArgumentException();
    return body;
  }

  private static void projectRows(ObjectNode out,JsonNode data,Set<String> keys,boolean compact) {
    var rows=out.putArray("rows");
    for (var item:data.get("items")) {
      var values=item.required("values");
      if (!values.isObject()) throw new IllegalArgumentException();
      var row=rows.addArray();
      for (var iri:keys) {
        var cell=values.path(iri);
        if (cell.isArray()) {
          var list=row.addArray();
          for (var value:cell) {
            // Avoid two extra quotes per element in dense lists. Keep long numbers
            // as strings so JavaScript never rounds a significant digit.
            if (compact && (value.isBoolean() || value.isNumber() && value.asText().length()<=14
                && !value.asText().contains("E"))) list.add(value);
            else list.add(scalar(value));
          }
        } else row.add(scalar(cell));
      }
    }
  }

  private byte[] encode(ObjectNode out) throws IOException {
    return json.writeValueAsString(out).getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  static String shorten(String text,int limit) {
    if (text.codePointCount(0,text.length())<=limit) return text;
    return text.substring(0,text.offsetByCodePoints(0,limit-1))+"…";
  }

  static String scalar(JsonNode value) {
    if (value.isContainerNode()) throw new IllegalArgumentException();
    return value.asText("");
  }

  private static ResponseEntity<?> publicationFailure(DomainFailure failure) {
    if(!it.comune.trieste.ouf.onboarding.application.RowRetry.temporary(failure.status().value())) return error(404,"");
    return error(503,Long.toString(ThsRetryAfter.seconds(failure)));
  }

  private static ResponseEntity<?> error(int status,String retryAfter) {
    String code=switch(status) {
      case 400 -> "UDP_INVALID_SEARCH_REQUEST";
      case 401 -> "THS_SESSION_EXPIRED";
      case 403 -> "THS_ACCESS_DENIED";
      case 404 -> "CSV_GENERATION_NOT_VISIBLE";
      case 422 -> ROW_TOO_LARGE;
      case 409 -> "PUBLISHED_DATA_CHANGED";
      default -> "THS_UNAVAILABLE";
    };
    if ("THS_UNAVAILABLE".equals(code)) status=503;
    var response=ResponseEntity.status(status).cacheControl(CacheControl.noStore());
    if (status==503) ThsRetryAfter.withDefault(response,ThsRetryAfter.seconds(retryAfter));
    return response.body(Map.of("code",code));
  }
}
