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
    return ResolutionThsApi.asset("published-data.html",MediaType.TEXT_HTML);
  }
  @GetMapping("/review.js") ResponseEntity<byte[]> script(HttpServletRequest request) throws IOException {
    SourceApiThs.principal(request);
    return ResolutionThsApi.asset("published-data.js",MediaType.valueOf("text/javascript"));
  }
  @GetMapping("/review.css") ResponseEntity<byte[]> css(HttpServletRequest request) throws IOException {
    SourceApiThs.principal(request);
    return ResolutionThsApi.asset("published-data.css",MediaType.valueOf("text/css"));
  }

  @GetMapping("/api/rows") ResponseEntity<?> rows(HttpServletRequest request) {
    var actor=SourceApiThs.principal(request);
    if (!(request.getAttribute(PermissionThsSecurity.PUBLISHED_TOKEN) instanceof OAuth2AccessToken token))
      return error(403,"");
    String id=request.getParameter("practice"),cursor=request.getParameter("cursor");
    if (id==null || !id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        || request.getParameterMap().values().stream().anyMatch(values->values.length!=1)
        || !Set.of("practice","cursor").containsAll(request.getParameterMap().keySet())
        || cursor!=null && (cursor.isBlank() || cursor.length()>MAX_CURSOR)) return error(400,"");
    RowCsvPractice.Published saved;
    try {
      saved=csv.published(actor,UUID.fromString(id));
    } catch (SecurityException denied) {
      return error(404,"");
    } catch (DomainFailure unavailable) {
      return error(unavailable.status().is5xxServerError()?503:404,"");
    }
    var query=json.createObjectNode().put("sourceId",saved.sourceId()).put("canonicalType",saved.canonicalType())
        .put("publicationRef",saved.publicationRef()).put("practiceRef",id).put("pageSize",PAGE_SIZE);
    if (cursor!=null) query.put("cursor",cursor);
    String authorization="Bearer "+token.getTokenValue();
    try {
      var post=HttpRequest.newBuilder(owner).timeout(Duration.ofSeconds(15))
          .header("Content-Type","application/json").header("Accept","application/json")
          .header("Authorization",authorization).POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(query))).build();
      var bytes=new ByteArrayOutputStream();
      var response=http.send(post,info->HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk->chunk.ifPresent(part->{
        if (part.length>MAX_BYTES-bytes.size()) throw new IllegalStateException();
        bytes.writeBytes(part);
      })));
      if (response.statusCode()!=200 && response.statusCode()!=422)
        return error(response.statusCode(),response.headers().firstValue("Retry-After").orElse(""));
      var data=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
          .<JsonNode>readValue(bytes.toByteArray());
      if (response.statusCode()==422)
        return error(ROW_TOO_LARGE.equals(data.path("code").textValue())?422:503,"");
      byte[] body=project(saved,data,authorization);
      return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(body);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      return error(503,"");
    } catch (IOException | NoSuchAlgorithmException | RuntimeException invalid) {
      return error(503,"");
    }
  }

  // Only UDP's ordered column set can select labels or values for this response.
  private byte[] project(RowCsvPractice.Published saved,JsonNode data,String authorization)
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
    terms.verify(card,authorization);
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
      descriptions.add(shorten(term.path("descriptionIt").asText(""),240));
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

    // Drop optional labels before compacting headings and values.
    if (out.remove("conceptLabels")!=null) {
      body=encode(out);
      if (body.length<=MAX_BYTES) return body;
    }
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
      var labels=out.objectNode();
      for (var iri:keys) {
        var cell=values.path(iri);
        if (!compact && cell.isTextual() && !cell.textValue().isBlank()) {
          var label=item.path("conceptLabels").path(iri);
          var text=label.path("text").textValue();
          var language=label.path("language").textValue();
          if (label.isObject() && label.size()==2 && text!=null && !text.isBlank()
              && language!=null && !language.isBlank())
            labels.set(Integer.toString(row.size()),label);
        }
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
      if (!labels.isEmpty())
        out.withObjectProperty("conceptLabels").set(Integer.toString(rows.size()-1),labels);
    }
  }

  private byte[] encode(ObjectNode out) throws IOException {
    return json.writeValueAsString(out).getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  private static String shorten(String text,int limit) {
    if (text.codePointCount(0,text.length())<=limit) return text;
    return text.substring(0,text.offsetByCodePoints(0,limit-1))+"…";
  }

  private static String scalar(JsonNode value) {
    if (value.isContainerNode()) throw new IllegalArgumentException();
    return value.asText("");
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
    if (status==503) response.header("Retry-After",delay(retryAfter));
    return response.body(Map.of("code",code));
  }

  private static String delay(String value) {
    if (value.matches("[0-9]{1,10}")) return value;
    try {
      java.time.ZonedDateTime.parse(value,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
      return value;
    } catch (java.time.format.DateTimeParseException invalid) {
      return "5";
    }
  }
}
