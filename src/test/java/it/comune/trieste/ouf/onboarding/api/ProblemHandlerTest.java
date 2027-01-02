package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.*;
import org.springframework.web.bind.MethodArgumentNotValidException;

class ProblemHandlerTest {
  private final ProblemHandler handler=new ProblemHandler();
  private final MockHttpServletRequest request=new MockHttpServletRequest();

  @ParameterizedTest
  @ValueSource(strings={"AUTH_RENEW_FROM_REQUIRED","AUTH_RENEW_INVALID_EXPIRY","AUTH_RENEW_DATE_ONLY",
      "AUTH_PROPOSAL_NO_CHANGE","AUTH_ROLE_LIMIT","AUTH_CSV_MANAGED_GRANTS_PROTECTED","CSV_READER_BINDING_MISMATCH"})
  void fixedCodesKeepTheBadRequestEnvelope(String code) {
    var response=handler.bad(new IllegalArgumentException(code),request);
    assertThat(response.getStatusCode().value()).isEqualTo(400);
    assertThat(response.getBody().getDetail()).isEqualTo(code);
    assertThat(response.getBody().getProperties()).containsEntry("code","ONB_BAD_REQUEST")
        .containsEntry("violations",List.of()).containsKey("correlationId");
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings={"AUTH_UNKNOWN_INPUT","CSV_UNTRUSTED_CONTENT","AUTH_RENEW_DATE_ONLY: input","invalid header [input]"})
  void arbitraryMessagesStayPrivate(String input) {
    assertThat(handler.bad(new IllegalArgumentException(input),request).getBody().getDetail()).isEqualTo("Invalid request");
  }

  @Test void dependencyWaitReachesBothHtmlAndJsonWithoutTheOwnerBody() {
    var failure=mock(org.springframework.web.client.RestClientResponseException.class);
    var headers=new org.springframework.http.HttpHeaders();
    headers.set("Retry-After","3600");
    when(failure.getResponseHeaders()).thenReturn(headers);
    for(String path:List.of("/trusted-human/managed-files/","/trusted-human/managed-files/api/example")) {
      var reply=handler.downstream(failure,new MockHttpServletRequest("GET",path));
      assertThat(reply.getHeaders().getFirst("Retry-After")).isEqualTo("3600");
    }
    verify(failure,never()).getResponseBodyAsString();
  }

  @Test void fieldErrorsKeepConstraintNamesWithoutRejectedValues() {
    var failure=mock(MethodArgumentNotValidException.class);
    var binding=mock(BindingResult.class);
    when(failure.getBindingResult()).thenReturn(binding);
    when(binding.getFieldErrors()).thenReturn(List.of(
        new FieldError("request","id","input",false,new String[]{"NotBlank"},null,"invalid input")));
    assertThat(handler.validation(failure,request).getBody().getProperties()).containsEntry("violations",
        List.of(Map.of("field","id","code","NotBlank","message","Invalid field value")));
  }
}
