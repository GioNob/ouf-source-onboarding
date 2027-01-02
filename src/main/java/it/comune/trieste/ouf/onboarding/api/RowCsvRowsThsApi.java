package it.comune.trieste.ouf.onboarding.api;

import static it.comune.trieste.ouf.onboarding.api.RowCsvValuesThsApi.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.application.*;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/**
 * The rows of a file for the person who loaded it: which ones enter, which ones wait and why, and what the person says
 * about them. Like {@link RowCsvValuesThsApi}, only inside the browser session of the trusted page: there is no owner
 * API, so no chatbot can read them or answer for the person. Nothing of the file is logged.
 */
@RestController
@RequestMapping("/trusted-human/onboarding/api")
@ConditionalOnProperty(name={"ouf.authorization.ths.enabled","ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},
    havingValue="true")
public class RowCsvRowsThsApi {
  private static final String KIND="CSV_ROWS";
  private final ManagedOnboardingReviewService reviews;
  private final ObjectMapper json;
  private final CsvLimits limits;

  RowCsvRowsThsApi(ManagedOnboardingReviewService reviews,ObjectMapper json,CsvLimits limits) {
    this.limits=limits;
    this.reviews=reviews;
    this.json=json;
  }

  @GetMapping("/{id}/rows") ResponseEntity<?> rows(@PathVariable String id,HttpServletRequest request) {
    return read(id,request,(actor,card,line)->reviews.humanRows(actor,card,line));
  }

  /** The practice whose file has no row that can enter. It has no card: the refusal in the chat gives this address. */
  @GetMapping("/practices/{id}/rows") ResponseEntity<?> refused(@PathVariable String id,HttpServletRequest request) {
    return read(id,request,(actor,practice,line)->{
      var rows=reviews.humanRefusedRows(actor,practice,line);
      if (!rows.path("answerable").asBoolean()) return rows;
      var csrf=SourceApiThs.csrf(request); // There is no card to bring it.
      return rows.put("csrfHeader",csrf.getHeaderName()).put("csrfToken",csrf.getToken());
    });
  }

  @GetMapping("/{id}/rows/list") ResponseEntity<?> list(@PathVariable String id,HttpServletRequest request) {
    return download(id,request,(actor,card)->reviews.humanRowList(actor,card));
  }

  @GetMapping("/practices/{id}/rows/list") ResponseEntity<?> refusedList(@PathVariable String id,HttpServletRequest request) {
    return download(id,request,(actor,practice)->reviews.humanRefusedRowList(actor,practice));
  }

  /** The complete choices of the person: the rows that are not data and the keys that the source guarantees. */
  @PostMapping(value="/{id}/rows",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> choose(@PathVariable String id,@RequestBody byte[] body,HttpServletRequest request) {
    return choose(id,body,request,reviews::humanRowChoice);
  }

  /** What the person says about the keys when there is no card. Nothing starts: the agent presents the proposal again. */
  @PostMapping(value="/practices/{id}/rows",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> answer(@PathVariable String id,@RequestBody byte[] body,HttpServletRequest request) {
    return choose(id,body,request,reviews::humanRefusedRowAnswer);
  }

  @PostMapping(value="/{id}/continue-visible",consumes=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> continueVisible(@PathVariable String id,@RequestBody byte[] body,HttpServletRequest request) {
    try {
      var actor=SourceApiThs.principal(request);
      if (!uuid(id) || body.length>512) return error(400,"THS_REVIEW_INVALID");
      JsonNode command=json.readerFor(JsonNode.class)
          .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .readValue(body);
      if (command.size()!=3 || !command.path("expectedVersion").isInt() || !command.path("revision").isInt()
          || !uuid(command.path("outcomeReceiptRef").asText())) return error(400,"THS_REVIEW_INVALID");
      var result=reviews.humanContinueVisible(actor,UUID.fromString(id),command.get("expectedVersion").intValue(),
          command.get("revision").intValue(),UUID.fromString(command.get("outcomeReceiptRef").asText()));
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    } catch (java.io.IOException invalid) {
      return error(400,"THS_REVIEW_INVALID");
    } catch (RuntimeException failure) {
      return RowCsvValuesThsApi.refused(failure,KIND);
    }
  }

  private interface Choosing { Map<String,Object> of(PrincipalContext actor,UUID id,RowCsvChoices.Command command); }

  private ResponseEntity<?> choose(String id,byte[] body,HttpServletRequest request,Choosing choosing) {
    try {
      var actor=SourceApiThs.principal(request);
      if (!uuid(id)) return error(400,"THS_REVIEW_INVALID");
      var result=choosing.of(actor,UUID.fromString(id),RowCsvChoices.parseCommand(body,limits));
      return ResponseEntity.status("VERIFYING".equals(result.get("state"))?202:200).cacheControl(CacheControl.noStore()).body(result);
    } catch (RuntimeException failure) {
      // The page stops at a refusal, and does not take it for an answer still to come.
      if (failure instanceof SecurityException || failure instanceof DomainFailure denied && denied.status()==HttpStatus.FORBIDDEN)
        return error(403,KIND+"_DENIED");
      if (failure instanceof DomainFailure known && (known.status()==HttpStatus.UNPROCESSABLE_ENTITY
          || known.status()==HttpStatus.PAYLOAD_TOO_LARGE)) return error(known.status().value(),known.code());
      return RowCsvValuesThsApi.refused(failure,KIND);
    }
  }

  private interface Reading { ObjectNode of(PrincipalContext actor,UUID id,Integer line); }
  private interface Listing { byte[] of(PrincipalContext actor,UUID id); }

  private ResponseEntity<?> read(String id,HttpServletRequest request,Reading reading) {
    try {
      var actor=SourceApiThs.principal(request);
      var line=request.getParameterValues("line");
      int size=request.getParameterMap().size();
      if (!uuid(id) || size>1 || size==1 && (line==null || line.length!=1 || !line[0].matches("[1-9][0-9]{0,8}")))
        return error(400,"THS_REVIEW_INVALID");
      var body=reading.of(actor,UUID.fromString(id),line==null?null:Integer.valueOf(line[0]));
      return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
          .body(json.writeValueAsBytes(body));
    } catch (JsonProcessingException impossible) {
      return failed(impossible,KIND);
    } catch (RuntimeException failure) {
      return RowCsvValuesThsApi.refused(failure,KIND);
    }
  }

  private ResponseEntity<?> download(String id,HttpServletRequest request,Listing listing) {
    try {
      var actor=SourceApiThs.principal(request);
      if (!uuid(id) || !request.getParameterMap().isEmpty()) return error(400,"THS_REVIEW_INVALID");
      return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv;charset=UTF-8")).cacheControl(CacheControl.noStore())
          .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\"righe-non-caricate.csv\"")
          .header("X-Content-Type-Options","nosniff").body(listing.of(actor,UUID.fromString(id)));
    } catch (RuntimeException failure) {
      return RowCsvValuesThsApi.refused(failure,KIND);
    }
  }

  private static boolean uuid(String id) { return id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"); }
}
