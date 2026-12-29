package it.comune.trieste.ouf.onboarding;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.onboarding.application.ManagedFileContentInspector;
import it.comune.trieste.ouf.onboarding.application.ExcelTables;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import it.comune.trieste.ouf.onboarding.api.ManagedFileStagingApi;
import it.comune.trieste.ouf.onboarding.api.TrustedActorResolver;
import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
import it.comune.trieste.ouf.onboarding.application.ManagedFileStagingStore;
import it.comune.trieste.ouf.onboarding.application.OnboardingService;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.charset.StandardCharsets;
import java.io.InputStream;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ManagedFileStagingApiTest {
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"rollback","absent","committed","unknown"})
  void onlyUnregisteredDerivedObjectCanBeRemoved(String outcome) throws Exception {
    var request=new MockHttpServletRequest();
    bind(request);
    byte[] data=ManagedIntakeFixtures.workbook();
    request.setContentType(ManagedFileContentInspector.XLSX);
    request.setContent(data);
    var inspector=new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment());
    request.addHeader("X-Excel-Choice","0:1:"+inspector.excel().preview(data,"xlsx",0,1).choice().fingerprint());
    var store=mock(ManagedFileStagingStore.class);
    var files=mock(ManagedFileService.class);
    var actors=mock(TrustedActorResolver.class);
    when(actors.requireHuman(request,"ouf.managed-source.file.upload"))
        .thenReturn(new OnboardingService.Actor("human:operator","HUMAN_USER",Set.of()));
    when(store.put(any(),anyLong(),anyString())).thenReturn("object://fixture/derived");
    RuntimeException failure=outcome.equals("rollback")?new org.springframework.transaction.UnexpectedRollbackException("rollback")
        :new org.springframework.transaction.TransactionSystemException("uncertain");
    when(files.registerExcel(anyString(),any(),any(),any(),any(),any())).thenThrow(failure);
    var reconcile=when(files.reconcileExcel(eq("object://fixture/derived"),any(),eq("human:operator"),eq("tenant-a")));
    var id=UUID.randomUUID();
    if (outcome.equals("committed")) reconcile.thenReturn(java.util.Optional.of(Map.of("asset_id",id)));
    else if (outcome.equals("unknown")) reconcile.thenThrow(new IllegalStateException("unknown"));
    else reconcile.thenReturn(java.util.Optional.empty());
    var api=new ManagedFileStagingApi(store,files,inspector,actors);
    if (outcome.equals("committed")) assertThat(api.upload(request,null).getBody()).containsEntry("asset_id",id);
    else assertThatThrownBy(()->api.upload(request,null)).hasMessage(outcome.equals("unknown")?"unknown":failure.getMessage());
    verify(store,times(Set.of("absent","rollback").contains(outcome)?1:0)).discard("object://fixture/derived");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"absent","committed","unknown"})
  void csvChecksCommitBeforeReleasingItsReference(String outcome) throws Exception {
    var request=new MockHttpServletRequest();
    bind(request);
    byte[] data="a,b\n1,2\n".getBytes(StandardCharsets.UTF_8);
    request.setContent(data);
    var store=mock(ManagedFileStagingStore.class);
    var files=mock(ManagedFileService.class);
    var actors=mock(TrustedActorResolver.class);
    when(actors.requireHuman(any(),anyString())).thenReturn(new OnboardingService.Actor("human:operator","HUMAN_USER"));
    var ref="object://fixture/"+UUID.randomUUID();
    when(store.put(any(),anyLong(),anyString())).thenReturn(ref);
    when(files.registerOwned(isNull(),eq(ref),any(),any(),anyLong(),any(),any(),any(),isNull()))
        .thenThrow(new org.springframework.transaction.TransactionSystemException("uncertain"));
    var recovery=when(files.reconcileUpload(eq(ref),any(),eq("text/csv"),eq("human:operator"),eq("tenant-a")));
    var id=UUID.randomUUID();
    if(outcome.equals("committed")) recovery.thenReturn(java.util.Optional.of(Map.of("asset_id",id)));
    else if(outcome.equals("unknown")) recovery.thenThrow(new IllegalStateException("unknown"));
    else recovery.thenReturn(java.util.Optional.empty());
    var api=new ManagedFileStagingApi(store,files,new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()),actors);
    if(outcome.equals("committed")) assertThat(api.upload(request,null).getBody()).containsEntry("asset_id",id);
    else assertThatThrownBy(()->api.upload(request,null)).hasMessage(outcome.equals("unknown")?"unknown":"uncertain");
    verify(store,times(outcome.equals("absent")?1:0)).discard(ref);
  }

  @Test void occupiedReaderDoesNotConsumeStagingBody() throws Exception {
    var request=spy(new MockHttpServletRequest());
    bind(request);
    request.setContentType(ManagedFileContentInspector.XLSX);
    request.setContent(new byte[]{1});
    request.addHeader("X-Excel-Choice","0:1:sha256:"+"0".repeat(64));
    var actors=mock(TrustedActorResolver.class);
    when(actors.requireHuman(request,"ouf.managed-source.file.upload"))
        .thenReturn(new OnboardingService.Actor("human:operator","HUMAN_USER",Set.of()));
    var inspector=new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment());
    var api=new ManagedFileStagingApi(null,null,inspector,actors);
    try (var occupied=inspector.excel().reserve()) {
      assertThatThrownBy(()->api.upload(request,null)).isInstanceOfSatisfying(DomainFailure.class,
          e->assertThat(e.code()).isEqualTo("ONB_EXCEL_BUSY"));
      verify(request,never()).getInputStream();
    }
  }
  private static void bind(MockHttpServletRequest request){request.setContentType("text/csv");request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,TestAuthorization.principal("human:operator","HUMAN",Set.of("ouf.managed-source.file.upload")));}
  @Test void uploadsOriginalBomBytesAndRegistersExactHash() throws Exception {
    byte[] csv="\uFEFFcinema,indirizzo\r\nA,Trieste\r\n".getBytes(StandardCharsets.UTF_8);
    var request=new MockHttpServletRequest();bind(request);request.setContent(csv);
    var store=mock(ManagedFileStagingStore.class);var files=mock(ManagedFileService.class);
    var actors=mock(TrustedActorResolver.class);var hashes=new CanonicalHash(new ObjectMapper());
    var actor=new OnboardingService.Actor("human:operator","HUMAN_USER",Set.of("ouf.managed-source.file.upload"));
    when(actors.requireHuman(request,"ouf.managed-source.file.upload")).thenReturn(actor);
    when(store.put(any(InputStream.class),eq((long)csv.length),eq("text/csv"))).thenAnswer(invocation->{
      assertThat(((InputStream)invocation.getArgument(0)).readAllBytes()).isEqualTo(csv);
      return "object://managed-files/91f68ba6-4849-451b-a3d7-5856d685e6d8";
    });
    request.addHeader("X-File-Name","Dati%20locali.csv");
    UUID asset=UUID.randomUUID();when(files.registerOwned(eq(null),anyString(),anyString(),eq("text/csv"),eq((long)csv.length),eq("human:operator"),anyString(),eq("tenant-a"),eq("Dati locali.csv"))).thenReturn(Map.of("asset_id",asset));
    var api=new ManagedFileStagingApi(store,files,new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()),actors);
    var response=api.upload(request,"sha256:"+hashes.ofBytes(csv).substring(7));
    assertThat(response.getStatusCode().value()).isEqualTo(201);
    verify(files).registerOwned(null,"object://managed-files/91f68ba6-4849-451b-a3d7-5856d685e6d8",hashes.ofBytes(csv),"text/csv",csv.length,"human:operator","retention://managed-files/30d","tenant-a","Dati locali.csv");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"true,true","true,false","false,true"})
  void xlsxAndCsvAreCheckedBeforeCustody(boolean sendWorkbook, boolean declareWorkbook) throws Exception {
    byte[] bytes = sendWorkbook ? ManagedIntakeFixtures.workbook() : new byte[]{65,10};
    String type = declareWorkbook ? ManagedFileContentInspector.XLSX : ManagedFileContentInspector.CSV;
    var request = new MockHttpServletRequest();
    bind(request);
    request.setContentType(type);
    request.setContent(bytes);
    var store = mock(ManagedFileStagingStore.class);
    var files = mock(ManagedFileService.class);
    var actors = mock(TrustedActorResolver.class);
    when(actors.requireHuman(request,"ouf.managed-source.file.upload"))
        .thenReturn(new OnboardingService.Actor("human:operator","HUMAN_USER",Set.of("ouf.managed-source.file.upload")));
    var inspector = new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment());
    var api = new ManagedFileStagingApi(store,files,inspector,actors);
    if (declareWorkbook) {
      assertThatThrownBy(() -> api.upload(request,null)).isInstanceOfSatisfying(DomainFailure.class,
          e -> assertThat(e.code()).isEqualTo("ONB_EXCEL_CHOICE"));
      verifyNoInteractions(store,files);
      var choice=inspector.excel().preview(sendWorkbook?bytes:ManagedIntakeFixtures.workbook(),"xlsx",0,1).choice();
      request.addHeader("X-Excel-Choice","0:1:"+choice.fingerprint());
      request.setContent(bytes);
    }
    if (sendWorkbook != declareWorkbook) {
      assertThatThrownBy(() -> api.upload(request,null)).isInstanceOfSatisfying(DomainFailure.class,
          e -> assertThat(e.code()).isEqualTo(declareWorkbook?"ONB_EXCEL_INVALID":"ONB_FILE_MEDIA_TYPE_MISMATCH"));
      verifyNoInteractions(store,files);
    } else {
      byte[] expected="id\r\n1\r\n".getBytes(StandardCharsets.UTF_8);
      when(store.put(any(),eq((long)expected.length),eq("text/csv"))).thenAnswer(call->{
        assertThat(call.<InputStream>getArgument(0).readAllBytes()).isEqualTo(expected);
        return "object://fixture/derived";
      });
      when(files.registerExcel(eq("object://fixture/derived"),eq(bytes),any(ExcelTables.Table.class),
          eq("human:operator"),eq("tenant-a"),isNull())).thenReturn(Map.of("asset_id",UUID.randomUUID()));
      assertThat(api.upload(request,null).getStatusCode().value()).isEqualTo(201);
      verify(files).registerExcel(eq("object://fixture/derived"),eq(bytes),
          argThat(table->java.util.Arrays.equals(expected,table.csv())),eq("human:operator"),eq("tenant-a"),isNull());
    }
  }

  @Test void mismatchedChecksumCannotWriteToMinio() throws Exception {
    var request=new MockHttpServletRequest();bind(request);request.setContent("id\n1\n".getBytes(StandardCharsets.UTF_8));
    var store=mock(ManagedFileStagingStore.class);var files=mock(ManagedFileService.class);
    var actors=mock(TrustedActorResolver.class);
    when(actors.requireHuman(request,"ouf.managed-source.file.upload"))
        .thenReturn(new OnboardingService.Actor("human:operator","HUMAN_USER",Set.of("ouf.managed-source.file.upload")));
    var api=new ManagedFileStagingApi(store,files,new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()),actors);
    assertThatThrownBy(()->api.upload(request,"sha256:"+"0".repeat(64))).isInstanceOf(DomainFailure.class).hasMessageContaining("checksum");
    verifyNoInteractions(store,files);
  }

  @Test void oversizedStreamIsRejectedBeforeStorageWrite() throws Exception {
    var request=new MockHttpServletRequest();bind(request);request.setContent(new byte[10*1024*1024+1]);
    var store=mock(ManagedFileStagingStore.class);var files=mock(ManagedFileService.class);
    var actors=mock(TrustedActorResolver.class);
    when(actors.requireHuman(request,"ouf.managed-source.file.upload"))
        .thenReturn(new OnboardingService.Actor("human:operator","HUMAN_USER",Set.of("ouf.managed-source.file.upload")));
    var api=new ManagedFileStagingApi(store,files,new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()),actors);
    assertThatThrownBy(()->api.upload(request,null)).isInstanceOf(DomainFailure.class).hasMessageContaining("csv.max-bytes");
    verifyNoInteractions(store,files);
  }
}

