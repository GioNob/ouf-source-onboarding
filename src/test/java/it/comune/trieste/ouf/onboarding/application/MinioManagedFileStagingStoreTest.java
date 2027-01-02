package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.*;
import io.minio.MinioClient;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class MinioManagedFileStagingStoreTest {
  /** With the conversions that the application itself installs: durations are written as text. */
  private static ApplicationContextRunner runner() {
    return new ApplicationContextRunner().withBean(StagingJournal.class,()->mock(StagingJournal.class)).withInitializer(ctx->ctx.getBeanFactory().setConversionService(
        org.springframework.boot.convert.ApplicationConversionService.getSharedInstance()));
  }

  @Test void startsFromTheDeploymentEnvironment(@TempDir Path directory) throws Exception {
    Path access=directory.resolve("access");
    Path secret=directory.resolve("secret");
    Files.writeString(access,"ouf-onboarding-staging\n");
    Files.writeString(secret,"fake-test-secret-only\n");
    var variables=Map.<String,Object>of(
        "OUF_ONBOARDING_STAGING_ENDPOINT","http://127.0.0.1:9000",
        "OUF_ONBOARDING_STAGING_BUCKET","ouf-managed-files",
        "OUF_ONBOARDING_STAGING_ACCESS_KEY_FILE",access.toString(),
        "OUF_ONBOARDING_STAGING_SECRET_KEY_FILE",secret.toString());
    runner()
        .withInitializer(ctx->ctx.getEnvironment().getPropertySources().addFirst(
            new SystemEnvironmentPropertySource("deployment",variables)))
        .withUserConfiguration(MinioManagedFileStagingStore.class,ManagedFileContentInspector.class)
        .run(ctx->{assertThat(ctx).hasNotFailed();assertThat(ctx).hasSingleBean(MinioManagedFileStagingStore.class);});
  }

  /** A store that accepts and says nothing, or says one byte at a time without ever finishing. */
  private static java.net.ServerSocket stuck(boolean trickle) throws java.io.IOException {
    var server=new java.net.ServerSocket(0,50,java.net.InetAddress.getLoopbackAddress());
    Thread.ofVirtual().start(()->{
      while (!server.isClosed()) try {
        var socket=server.accept();
        Thread.ofVirtual().start(()->{
          try (socket) {
            var out=socket.getOutputStream();
            if (trickle) out.write("HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\n".getBytes());
            while (!server.isClosed()) {
              if (trickle) out.write('x');
              Thread.sleep(50);
            }
          } catch (Exception closed) { }
        });
      } catch (java.io.IOException closed) { }
    });
    return server;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void aStoreThatNeverAnswersGivesTheReadingPlaceBack(boolean trickle,@TempDir Path directory) throws Exception {
    Path key=Files.writeString(directory.resolve("key"),"fake-test-secret-only");
    try (var server=stuck(trickle)) {
      runner().withPropertyValues(
          "ouf.onboarding.staging.endpoint=http://127.0.0.1:"+server.getLocalPort(),
          "ouf.onboarding.staging.bucket=ouf-managed-files",
          "ouf.onboarding.staging.access-key-file="+key,"ouf.onboarding.staging.secret-key-file="+key,
          "ouf.onboarding.staging.idle-timeout=PT0.3S","ouf.onboarding.staging.call-timeout=PT1S")
          .withUserConfiguration(MinioManagedFileStagingStore.class,ManagedFileContentInspector.class)
          .run(ctx->{
            var storage=ctx.getBean(MinioManagedFileStagingStore.class);
            String ref="object://managed-files/"+java.util.UUID.randomUUID();
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(10),()->{
              assertThatThrownBy(()->storage.get(ref)).hasMessageContaining("read failed");
              assertThat(storage.missing(ref)).isFalse();
              assertThatThrownBy(()->storage.put(new ByteArrayInputStream(new byte[]{1}),1,"text/csv")).hasMessageContaining("write failed");
              assertThatThrownBy(()->storage.delete(ref)).hasMessageContaining("delete failed");
            });
          });
    }
  }

  @Test void aTimeoutWithoutAnEndIsRefused(@TempDir Path directory) throws Exception {
    Path key=Files.writeString(directory.resolve("key"),"fake-test-secret-only");
    for (String name:java.util.List.of("connect-timeout","idle-timeout","call-timeout"))
      runner().withPropertyValues("ouf.onboarding.staging.endpoint=http://127.0.0.1:9000",
          "ouf.onboarding.staging.bucket=ouf-managed-files","ouf.onboarding.staging.access-key-file="+key,
          "ouf.onboarding.staging.secret-key-file="+key,"ouf.onboarding.staging."+name+"=PT0S")
          .withUserConfiguration(MinioManagedFileStagingStore.class,ManagedFileContentInspector.class)
          .run(ctx->assertThat(ctx).as(name).getFailure().rootCause().hasMessageContaining("must be positive"));
  }

  @Test void reservationIsDurableBeforeTheFirstByteEvenOnLostPutReply() throws Exception {
    var minio=mock(MinioClient.class);
    var journal=mock(StagingJournal.class);
    var storage=new MinioManagedFileStagingStore(minio,"ouf-managed-files",
        new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()),journal);
    when(minio.putObject(any())).thenThrow(new java.io.EOFException());
    assertThatThrownBy(()->storage.put(new ByteArrayInputStream(new byte[]{1}),1,"text/csv"))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class);
    var ref=org.mockito.ArgumentCaptor.forClass(String.class);
    var order=inOrder(journal,minio);
    order.verify(journal).reserve(ref.capture(),any());
    order.verify(minio).putObject(argThat(a->("object://"+a.object()).equals(ref.getValue())));
    verify(minio,never()).removeObject(any());
  }

  @Test void rejectsNonManagedReferencesBeforeMinioAccess(){
    var minio=mock(MinioClient.class);
    var storage=new MinioManagedFileStagingStore(minio,"ouf-managed-files",new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()),mock(StagingJournal.class));
    assertThatThrownBy(()->storage.get("object://other-bucket/file.csv"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reference");
    assertThatThrownBy(()->storage.get("object://managed-files/../../secret"))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(minio);
  }

  @Test void deletesOnlyItsOwnObjectAndReportsAFailure() throws Exception {
    var minio=mock(MinioClient.class);
    var storage=new MinioManagedFileStagingStore(minio,"ouf-managed-files",new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()),mock(StagingJournal.class));
    String id=java.util.UUID.randomUUID().toString();
    storage.delete("object://managed-files/"+id);
    verify(minio).removeObject(argThat(a->"ouf-managed-files".equals(a.bucket()) && ("managed-files/"+id).equals(a.object())));
    assertThatThrownBy(()->storage.delete("object://managed-files/../../secret")).isInstanceOf(IllegalArgumentException.class);
    verifyNoMoreInteractions(minio);
    doThrow(new java.io.IOException("closed")).when(minio).removeObject(any());
    assertThatThrownBy(()->storage.delete("object://managed-files/"+id))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class).hasMessageContaining("delete failed");
  }

  @Test void onlyTheStoreItselfSaysThatAFileIsGone() throws Exception {
    var minio=mock(MinioClient.class);
    var storage=new MinioManagedFileStagingStore(minio,"ouf-managed-files",new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()),mock(StagingJournal.class));
    String ref="object://managed-files/"+java.util.UUID.randomUUID();
    assertThat(storage.missing(ref)).isFalse();
    for (String code:java.util.List.of("NoSuchKey","AccessDenied","NoSuchBucket")) {
      var refused=mock(io.minio.errors.ErrorResponseException.class);
      when(refused.errorResponse()).thenReturn(new io.minio.messages.ErrorResponse(code,"","","","","",""));
      doThrow(refused).when(minio).statObject(any());
      assertThat(storage.missing(ref)).as(code).isEqualTo("NoSuchKey".equals(code));
    }
    doThrow(new java.io.IOException("closed")).when(minio).statObject(any());
    assertThat(storage.missing(ref)).isFalse();
  }

  @Test void rejectsOversizedInputBeforeMinioAccess(){
    var minio=mock(MinioClient.class);
    var storage=new MinioManagedFileStagingStore(minio,"ouf-managed-files",new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()),mock(StagingJournal.class));
    assertThatThrownBy(()->storage.put(new ByteArrayInputStream(new byte[1]),10*1024*1024+1L,"text/csv"))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class).hasMessageContaining("csv.max-bytes");
    verifyNoInteractions(minio);
  }
}
