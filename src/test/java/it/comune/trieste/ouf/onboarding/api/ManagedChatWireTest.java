package it.comune.trieste.ouf.onboarding.api;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import org.springframework.http.server.*;
import org.springframework.mock.web.*;

class ManagedChatWireTest {
  // Gateway tools/lua/csv_chat_errors.lua, including the seven reader errors.
  @Test void publicRowErrorsSurviveSerializationWithoutOwnerText() throws Exception {
    var codes="""
        ROW_STALE_VERSION ONB_COMMAND_KEY_CONFLICT SERVICE_CREDENTIAL_REJECTED INVALID_TOKEN
        ACCESS_POLICY_REQUIRED CHANGE_NOT_REQUESTED CODELIST_ABSTAIN CODELIST_CODES CODELIST_COVERAGE
        CODELIST_DECISION_REQUIRED CODELIST_PERIOD CODELIST_PIN CODELIST_REVERIFY_REQUIRED
        CSV_ACCESS_LABEL_UNSUPPORTED CSV_ALL_ROWS_QUARANTINED CSV_BASE_CHANGED CSV_CONCEPT_REQUIRES_MAP_OR_LIST
        CSV_CONFLICT CSV_CONSTRUCTOR CSV_CONSTRUCTOR_INPUTS CSV_FILE_CHANGED CSV_IDENTITY_READER_FORBIDDEN
        CSV_KEY_CHANGE CSV_LOCAL_KEY_INVALID CSV_LOCAL_KEY_USAGE CSV_NATIVE_PROPERTY CSV_NATIVE_READER
        CSV_POINT_REQUIRES_LAT_LON CSV_READER_BINDING_MISMATCH CSV_READER_LEADING_ZERO CSV_READER_LIMIT
        CSV_READER_PROOF_INVALID CSV_READER_PROOF_MISMATCH CSV_RECORD_PROPERTY_REQUIRED CSV_RENAME
        CSV_REQUEST_SHAPE_REJECTED CSV_ROW_NUMBER_MIXED CSV_ROW_NUMBER_USAGE CSV_SERVICE_WAIT
        CSV_TYPED_NOT_NEGOTIATED CSV_VOCABULARY_UNVERIFIED DECIMAL_CONSTRAINT DUPLICATE_DEFAULT
        EXCLUDED_CONDITION EXCLUDED_DEPENDENCY GROUP_CONDITION GROUP_MISSING GROUP_OVERLAP GROUP_REASON
        IDEMPOTENCY_KEY_REUSE IDENTICAL_ROWS INPUT_DEPENDENCY JOIN_TYPE KEY_INCOMPLETE KEY_SCOPE
        KEY_UNIQUENESS_OR_MINIMALITY LEAF_COVERAGE LIST_DEPENDENCY LIST_TARGET LIST_TYPE NODE_CYCLE NODE_KEY
        NODE_PORTION NODE_SCOPE NO_RECORD_GROUP ONB_BAD_REQUEST ONB_CONFIGURATION_WAIT ONB_DEPENDENCY_FAILURE
        ONB_DISTINCT_VALUES_CURSOR_INVALID ONB_FILE_ASSET_NOT_FOUND ONB_FILE_FIELD_DECISION_INVALID
        ONB_FILE_LIMIT_EXCEEDED ONB_FILE_MEDIA_TYPE_MISMATCH ONB_FILE_MEDIA_TYPE_UNSUPPORTED
        ONB_FILE_OWNER_SCOPE_UNPROVEN ONB_FILE_PROFILE_NOT_FOUND ONB_GOVERNED_IDENTITY_INVALID
        ONB_HEADER_NOT_CONFIRMED ONB_MANAGED_EXECUTION_PROPOSAL_INVALID ONB_MANAGED_FILE_RECEIPT_INVALID
        ONB_PERSISTENCE_FAILURE ONB_PROFILE_PAGE_FORMAT_UNSUPPORTED ONB_PROFILE_PAGE_INVALID
        ONB_PROFILE_UNIT_NOT_FOUND ONB_READ_OPTIONS_UNSUPPORTED ONB_REQUEST_FAILED ONB_REVIEW_ARGUMENTS_INVALID
        ONB_REVIEW_INTERNAL_ERROR ONB_UNIT_ALREADY_BOUND ONB_UNIT_ASSET_ALREADY_BOUND
        ONB_UNIT_FORMAT_UNSUPPORTED ONB_UNIT_PROFILE_CHANGED ONB_UNIT_PROFILE_OUTDATED ONB_UNIT_REJECTED
        ONB_UNIT_SCHEMA_CHANGED ONB_UNIT_SELECTION_CHANGED PAIR_FIELD PREVIOUS_BASIS RECHECK_COLLISIONS
        RECHECK_DEPENDENCIES RECORD_GROUP_REF RECORD_KEY ROOT_SHADOW ROW_ARGUMENTS ROW_AUTHORITY_REQUIRED
        ROW_DATASET ROW_DENIED ROW_EXECUTION_PINS ROW_ID ROW_INVALID ROW_LEAF ROW_PENDING_BASIS ROW_PIN_PENDING
        ROW_REFUSED ROW_SIZE ROW_STALE SEM_ASSESS_BINDING_STALE SEM_TERM_NOT_IN_RELEASE TRANSFORM_TYPE
        UDP_STORE_FULL UNKNOWN_CHANGE UNKNOWN_PARENT VALUE_EVIDENCE_MISSING
        """.strip().split("\\s+");
    assertEquals(123,Set.of(codes).size());
    var request=new ServletServerHttpRequest(new MockHttpServletRequest("POST",RowModelApi.PATH+"/propose"));
    var servlet=new MockHttpServletResponse();
    servlet.setStatus(409);
    var response=new ServletServerHttpResponse(servlet);
    var json=new ObjectMapper();
    for (String code:java.util.stream.Stream.concat(Arrays.stream(codes),java.util.stream.Stream.of("PRIVATE_CODE")).toList()) {
      var problem=ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,SENTINEL);
      problem.setProperty("code",code);
      problem.setProperty("next",Map.of("userMessage",SENTINEL));
      for (var body:List.of(problem,problem.getProperties())) {
        var result=json.readTree(json.writeValueAsBytes(wire.beforeBodyWrite(body,null,MediaType.APPLICATION_JSON,null,request,response)));
        assertEquals(code.equals("PRIVATE_CODE")?"ONB_REQUEST_FAILED":code,result.path("code").asText(),code);
        assertEquals("OWNER_ERROR",result.path("reasonCode").asText());
        assertFalse(result.toString().contains(SENTINEL));
        assertFalse(result.toString().contains("PRIVATE_CODE"));
      }
    }
  }

  private final ManagedMcpErrorObservation wire=new ManagedMcpErrorObservation();
  private static final String SENTINEL="192.0.2.173 02:00:00:89:05:AB FW_SENT_899 SHEET_SENT_899 13.7654321";

  @Test void noRawErrorsOrReplayedReviewFields() throws Exception {
    for (var route:List.of("managed-file-mcp/preview","managed-file-mcp/review-read","managed-file-mcp/create",
        "managed-file-mcp/review-prepare","source-revision-mcp/prepare","source-revision-mcp/read")) {
      var request=new ServletServerHttpRequest(new MockHttpServletRequest("POST","/api/internal/v1/onboarding/"+route));
      var servlet=new MockHttpServletResponse();
      var response=new ServletServerHttpResponse(servlet);
      var problem=ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,SENTINEL);
      problem.setProperty("code","ONB_BAD_REQUEST");
      problem.setProperty("unknown",SENTINEL);
      var body=Map.of("state","IN_REVIEW","unknown",SENTINEL,"diagnostics",List.of(SENTINEL),
          "next",Map.of("action","POLL","userMessage",SENTINEL,"future",SENTINEL));
      var json=new ObjectMapper();
      servlet.setStatus(400);
      for (var failure:List.of(body,problem)) {
        var result=wire.beforeBodyWrite(failure,null,MediaType.APPLICATION_JSON,null,request,response);
        assertFalse(json.writeValueAsString(result).contains(SENTINEL));
        assertEquals("ERROR",json.valueToTree(result).path("workflowState").asText());
      }
      if (!route.endsWith("/preview")) {
        servlet.setStatus(200);
        var result=json.valueToTree(wire.beforeBodyWrite(body,null,MediaType.APPLICATION_JSON,null,request,response));
        assertEquals("IN_REVIEW",result.path("state").asText());
        assertFalse(result.toString().contains(SENTINEL));
      }
    }
  }
}
