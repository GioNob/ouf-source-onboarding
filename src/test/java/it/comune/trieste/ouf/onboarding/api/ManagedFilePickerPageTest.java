package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import java.time.Instant;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.*;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.*;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class ManagedFilePickerPageTest {
  @Test void busyBeforePreviewReadAndOnlyKnownGatewayRefusalCanRepeat() throws Exception {
    var picker=new ManagedFilePickerPage("https://gateway.example/api/managed-sources/v1/files",
        false,null,mock(TrustedActorResolver.class),new ObjectMapper(),null,inspector);
    var request=spy(new MockHttpServletRequest("POST","/trusted-human/managed-files/upload"));
    request.setContentType(ManagedFileContentInspector.XLSX);
    request.setAttribute("ouf.permissionThsSession",true);
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,
        TestAuthorization.principal("persona","HUMAN",java.util.Set.of("ouf.managed-source.file.upload")));
    try (var occupied=inspector.excel().reserve()) {
      var response=picker.preview(request,null,null,null);
      assertThat(response.getStatusCode().value()).isEqualTo(429);
      assertThat(response.getBody().toString()).contains("ONB_EXCEL_BUSY");
      verify(request,never()).getInputStream();
    }
    assertThat(picker.readerBusy(new ByteArrayInputStream("{\"code\":\"ONB_EXCEL_BUSY\"}".getBytes()))).isTrue();
    assertThat(picker.readerBusy(new ByteArrayInputStream("{\"code\":\"RATE_LIMIT\"}".getBytes()))).isFalse();
    assertThat(picker.readerBusy(null)).isFalse();
    assertThat(picker.excelRefusal(new ByteArrayInputStream(
        "{\"code\":\"ONB_EXCEL_EMPTY_SHEET\",\"detail\":\"ignored\"}".getBytes())))
        .containsEntry("detail","Il foglio è vuoto. Scegline un altro.");
    assertThat(picker.excelRefusal(new ByteArrayInputStream("{\"code\":\"UNKNOWN\"}".getBytes()))).isNull();
  }
  @Test void excelPreviewRequiresHumanAndLeavesNoReceipt() throws Exception {
    var receipts=mock(it.comune.trieste.ouf.onboarding.application.ManagedFileChatHandoff.class);
    var actors=mock(TrustedActorResolver.class);
    var picker=new ManagedFilePickerPage("https://gateway.example/api/managed-sources/v1/files",
        false,null,actors,new ObjectMapper(),receipts,inspector);
    var request=new MockHttpServletRequest("POST","/trusted-human/managed-files/upload");
    request.setContentType("application/vnd.ms-excel");
    try (var book=new org.apache.poi.hssf.usermodel.HSSFWorkbook(); var out=new java.io.ByteArrayOutputStream()) {
      var sheet=book.createSheet();
      sheet.createRow(0).createCell(0).setCellValue("id");
      sheet.createRow(1).createCell(0).setCellValue(1);
      book.write(out);
      request.setContent(out.toByteArray());
    }
    assertThatThrownBy(()->picker.preview(request,null,null,null)).isInstanceOf(ResponseStatusException.class);
    request.setAttribute("ouf.permissionThsSession",true);
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,
        TestAuthorization.principal("persona","HUMAN",java.util.Set.of("ouf.managed-source.file.upload")));
    var response=picker.preview(request,null,null,null);
    verify(actors).requireHuman(request,"ouf.managed-source.file.upload");
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(response.getBody()).isInstanceOfSatisfying(
        it.comune.trieste.ouf.onboarding.application.ExcelTables.Preview.class,p->assertThat(p.headerRow()).isEqualTo(1));
    verifyNoInteractions(receipts);
  }

  @Test void sessionReadsOnlyTheOwnedUploadOutcome() {
    var receipts=mock(it.comune.trieste.ouf.onboarding.application.ManagedFileChatHandoff.class);
    var picker=new ManagedFilePickerPage("https://gateway.example/api/managed-sources/v1/files",
        false,null,mock(TrustedActorResolver.class),new ObjectMapper(),receipts,inspector);
    var request=new MockHttpServletRequest("GET","/trusted-human/managed-files/session");
    var id=java.util.UUID.randomUUID();
    request.setParameter("handoff",id.toString());
    assertThatThrownBy(()->picker.session(request)).isInstanceOf(ResponseStatusException.class);
    verifyNoInteractions(receipts);
    var principal=TestAuthorization.principal("persona","HUMAN",java.util.Set.of("ouf.managed-source.file.upload"));
    request.setAttribute("ouf.permissionThsSession",true);
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,principal);
    request.setAttribute(org.springframework.security.web.csrf.CsrfToken.class.getName(),
        new org.springframework.security.web.csrf.DefaultCsrfToken("X-CSRF","_csrf","fixture"));
    when(receipts.picker(id,false,principal.context().tenantId(),principal.context().subjectId()))
        .thenReturn(java.util.Map.of("uploadStatus","STAGED"));
    assertThat(picker.session(request).getBody()).containsEntry("uploadStatus","STAGED").doesNotContainKey("assetId");
    request.setParameter("receipt",id.toString());
    assertThatThrownBy(()->picker.session(request)).isInstanceOf(ResponseStatusException.class);
    request.removeParameter("handoff");
    var asset=java.util.UUID.randomUUID();
    when(receipts.picker(id,true,principal.context().tenantId(),principal.context().subjectId()))
        .thenReturn(java.util.Map.of("uploadStatus","STAGED","assetId",asset.toString()));
    assertThat(picker.session(request).getBody()).containsEntry("assetId",asset.toString());
  }

  @Test void gatewayUploadRequiresSecureOriginOrExplicitInternalBinding() {
    var path="/api/managed-sources/v1/files";
    for (var host:java.util.List.of("https://gateway.example:9443","http://localhost","http://127.0.0.1:8080"))
      assertThatCode(()->picker(host+path,false)).doesNotThrowAnyException();
    String legacy="http://ouf-apisix:9080"+path;
    assertThatThrownBy(()->picker(legacy,false)).isInstanceOf(IllegalArgumentException.class);
    assertThatCode(()->picker(legacy,true)).doesNotThrowAnyException();
    for (String invalid:java.util.List.of("http://gateway.example"+path,"http://ouf-apisix:8080"+path,
        "http://localhost.example"+path,"https://user@gateway"+path,"https://gateway"+path+"?q",
        "https://gateway"+path+"#fragment","https://gateway/other","https://"+path,"ftp://localhost"+path))
      assertThatThrownBy(()->picker(invalid,true)).isInstanceOf(IllegalArgumentException.class);
  }

  private void picker(String url,boolean internal) {
    new ManagedFilePickerPage(url,internal,null,null,null,null,inspector);
  }
  final ManagedFileContentInspector inspector = new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment());
  final ManagedFileContentInspector.Format csvFormat = inspector.requireFormat("text/csv");

  @Test void libraryDiagnosticsNeverEnterProblemsOrCsvHeaders() throws Exception {
    var handler=new ProblemHandler();
    var request=new MockHttpServletRequest("POST","/trusted-human/managed-files/upload");
    var csv="MARKER_A,,MARKER_B\n1,2,3".getBytes(StandardCharsets.UTF_8);
    var error=catchThrowableOfType(IllegalArgumentException.class,()->inspector.csvHeader(csv));
    assertThat(error).hasMessage("headers must be non-empty and unique");
    assertThatThrownBy(()->new it.comune.trieste.ouf.onboarding.application.ManagedFileProfiler().profile(csv,"text/csv"))
        .hasMessage("headers must be non-empty and unique");
    assertThat(new ObjectMapper().writeValueAsString(handler.bad(error,request).getBody()))
        .doesNotContain("MARKER_A","MARKER_B");
  }

  @Test void unrelatedLibraryAndValidationMessagesArePrivate() throws Exception {
    var handler=new ProblemHandler();
    var request=new MockHttpServletRequest();
    var bad=handler.bad(new NumberFormatException("MARKER_A"),request).getBody();
    var errors=new org.springframework.validation.BeanPropertyBindingResult(new Object(),"fixture");
    errors.addError(new org.springframework.validation.FieldError("fixture","value","MARKER_B"));
    var failure=mock(org.springframework.web.bind.MethodArgumentNotValidException.class);
    when(failure.getBindingResult()).thenReturn(errors);
    var validation=handler.validation(failure,request).getBody();
    for(var body:java.util.List.of(bad,validation)){
      assertThat(body.getTitle()).isEqualTo("ONB_BAD_REQUEST");
      assertThat(new ObjectMapper().writeValueAsString(body)).doesNotContain("MARKER_A","MARKER_B");
    }
  }

  // The Gateway removes X-OUF-* from the browser request: the name travels outside the reserved headers.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={
      "id,label","CODICE;Nome;Data","a,b,c","campo_0;campo_1","column_0,column_1",
      "Mario,Rossi","id,123","1;2","via Roma;Trieste"})
  void everyCsvShowsTheFirstRowForConfirmation(String first) throws Exception {
    var page=new ManagedFilePickerPage("https://gateway.example/api/managed-sources/v1/files",
        false,null,mock(TrustedActorResolver.class),new ObjectMapper(),null,inspector);
    var request=new MockHttpServletRequest("POST","/trusted-human/managed-files/upload");
    request.setContentType("text/csv");
    request.setAttribute("ouf.permissionThsSession",true);
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,
        TestAuthorization.principal("persona","HUMAN",java.util.Set.of("ouf.managed-source.file.upload")));
    request.setContent((first+"\n"+first+"\n").getBytes(StandardCharsets.UTF_8));
    assertThat(page.preview(request,null,null,null).getBody()).isEqualTo(java.util.Map.of(
        "columns",java.util.List.of(first.split("[;,]"))));
    String digest=it.comune.trieste.ouf.onboarding.application.ExcelTables.digest(request.getContentAsByteArray());
    assertThatThrownBy(()->page.upload(request,digest,null)).hasMessageContaining("ONB_HEADER_NOT_CONFIRMED");
    request.addHeader("X-Confirmed-CSV","sha256:"+"0".repeat(64));
    assertThatThrownBy(()->page.upload(request,digest,null)).hasMessageContaining("ONB_HEADER_NOT_CONFIRMED");
  }

  @Test void uploadCarriesTheReceiptAndFileNameToTheGateway() throws Exception {
    byte[] csv="id\n1\n".getBytes(StandardCharsets.UTF_8);
    var asset=java.util.UUID.randomUUID();
    var receipt=java.util.UUID.randomUUID();
    try {
      var login=mock(OAuth2AuthenticationToken.class);
      when(login.getAuthorizedClientRegistrationId()).thenReturn("ouf-ths");
      when(login.getName()).thenReturn("persona");
      SecurityContextHolder.getContext().setAuthentication(login);
      var registration=ClientRegistration.withRegistrationId("ouf-ths").clientId("c")
          .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS).tokenUri("https://example.invalid/token").build();
      var clients=mock(OAuth2AuthorizedClientService.class);
      when(clients.loadAuthorizedClient("ouf-ths","persona")).thenReturn(new OAuth2AuthorizedClient(registration,"persona",
          new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,"human",Instant.now(),Instant.now().plusSeconds(60))));
      var handoffs=mock(it.comune.trieste.ouf.onboarding.application.ManagedFileChatHandoff.class);
      when(handoffs.begin(any(),any(),anyLong(),any(),any(),any(),any(),any(),any(),any()))
          .thenReturn(new it.comune.trieste.ouf.onboarding.application.ManagedFileChatHandoff.Upload(
              java.util.UUID.randomUUID(),"tenant-a","persona","fixture",receipt));
      when(handoffs.registered(any())).thenReturn(java.util.Map.of("asset_id",asset));
      var page=spy(new ManagedFilePickerPage("https://gateway.example/api/managed-sources/v1/files",
          false,clients,mock(TrustedActorResolver.class),new ObjectMapper(),handoffs,inspector));
      for (String name:new String[]{"Societ%C3%A0%2C%20elenco.csv",null,"non ammesso"}) {
        var connection=mock(java.net.HttpURLConnection.class);
        doReturn(connection).when(page).openUpload();
        var out=new java.io.ByteArrayOutputStream();
        when(connection.getOutputStream()).thenReturn(out);
        when(connection.getResponseCode()).thenReturn(201);
        when(connection.getInputStream()).thenReturn(new ByteArrayInputStream(("{\"asset_id\":\""+asset+"\"}").getBytes(StandardCharsets.UTF_8)));
        var request=new MockHttpServletRequest("POST","/trusted-human/managed-files/upload");
        request.setAttribute("ouf.permissionThsSession",true);
        request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,
            TestAuthorization.principal("persona","HUMAN",java.util.Set.of("ouf.managed-source.file.upload")));
        request.setContentType("text/csv");
        request.setContent(csv);
        String digest=it.comune.trieste.ouf.onboarding.application.ExcelTables.digest(csv);
        request.addHeader("X-Confirmed-CSV",digest);
        request.addHeader("X-Upload-Receipt",java.util.UUID.randomUUID().toString());
        if (name!=null) request.addHeader("X-File-Name",name);
        assertThat(page.upload(request,digest,null).getStatusCode().value()).isEqualTo(201);
        verify(connection).setRequestProperty("X-Upload-Receipt",receipt.toString());
        verify(connection).setReadTimeout(40000);
        if(name!=null && !name.contains(" ")) verify(connection).setRequestProperty("X-File-Name",name);
        else verify(connection,never()).setRequestProperty(eq("X-File-Name"),any());
        assertThat(out.toByteArray()).isEqualTo(csv);
      }
    } finally {
      SecurityContextHolder.clearContext();
    }
  }

  @Test void attachedCsvNeedsAnAuthenticatedOwnerAndOneExplicitConfirmation() throws Exception {
    var files=mock(it.comune.trieste.ouf.onboarding.application.ManagedFileService.class);
    var actors=mock(TrustedActorResolver.class);
    var json=new ObjectMapper();
    var attached=new ManagedCsvHeaderPage(files,actors,inspector,json);
    var picker=new ManagedFilePickerPage("https://gateway.example/api/managed-sources/v1/files",
        false,null,actors,json,null,inspector);
    var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(picker,attached).build();
    var asset=java.util.UUID.randomUUID();
    var profile=java.util.UUID.randomUUID();
    var url="/trusted-human/managed-files/";
    var selection="?assetId="+asset+"&profileId="+profile;
    var request=new MockHttpServletRequest("GET",url);
    var fingerprint="sha256:"+"a".repeat(64);
    assertThatThrownBy(()->attached.header(asset,profile,request)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->attached.confirm(asset,profile,fingerprint,request)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(files);
    var person=TestAuthorization.principal("owner","HUMAN",java.util.Set.of("ouf.managed-source.file.upload","ouf.managed-source.preview"));
    var csrf=new org.springframework.security.web.csrf.DefaultCsrfToken("X-CSRF","_csrf","fixture");
    var attrs=java.util.Map.<String,Object>of("ouf.permissionThsSession",true,ServletAuthorization.TRUSTED_PRINCIPAL,person,
        org.springframework.security.web.csrf.CsrfToken.class.getName(),csrf);
    when(files.csvHeader(asset,profile,"tenant-a","owner")).thenReturn(
        new it.comune.trieste.ouf.onboarding.application.ManagedFileService.CsvHeader(java.util.List.of("Mario","Rossi"),fingerprint,false));
    SecurityContextHolder.getContext().setAuthentication(mock(OAuth2AuthenticationToken.class));
    try {
      var read=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url+"session"+selection)
          .with(r->{attrs.forEach(r::setAttribute);return r;})).andReturn().getResponse();
      assertThat(read.getStatus()).isEqualTo(200);
      assertThat(read.getHeader("Cache-Control")).contains("no-store");
      var shown=json.readTree(read.getContentAsByteArray());
      assertThat(shown.at("/header/columns")).isEqualTo(json.valueToTree(java.util.List.of("Mario","Rossi")));
      verify(files,never()).confirmCsvHeader(any(),any(),any(),any(),any());
      var result=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url+"upload"+selection)
          .with(r->{attrs.forEach(r::setAttribute);return r;}).header("X-CSRF","fixture").header("X-Confirmed-CSV",shown.at("/header/fingerprint").asText()))
          .andReturn().getResponse();
      assertThat(result.getStatus()).isEqualTo(200);
      verify(files).confirmCsvHeader(asset,profile,"tenant-a","owner",fingerprint);
    } finally { SecurityContextHolder.clearContext(); }
  }

  @Test void streamsChunkedRequestWhenContentLengthIsUnknown() throws Exception {
    byte[] csv = "id,label\n1,Trieste\n".getBytes(StandardCharsets.UTF_8);
    assertThat(ManagedFilePickerPage.verifiedBody(new ByteArrayInputStream(csv), -1, csvFormat, inspector)).isEqualTo(csv);
  }

  @Test void rejectsOversizeWithoutForwardingExcessBytes() {
    InputStream source = new InputStream() {
      int remaining = 10 * 1024 * 1024 + 1;
      @Override public int read() { return remaining-- > 0 ? 'x' : -1; }
    };
    assertThatThrownBy(() -> ManagedFilePickerPage.verifiedBody(source, -1, csvFormat, inspector))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,
            e -> assertThat(e.properties()).containsEntry("limit","csv.max-bytes"));
  }

  @Test void rejectsTruncatedDeclaredBody() {
    var source = new ByteArrayInputStream("id\n".getBytes(StandardCharsets.UTF_8));
    assertThatThrownBy(() -> ManagedFilePickerPage.verifiedBody(source, 10, csvFormat, inspector))
        .isInstanceOfSatisfying(ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
  }
}
