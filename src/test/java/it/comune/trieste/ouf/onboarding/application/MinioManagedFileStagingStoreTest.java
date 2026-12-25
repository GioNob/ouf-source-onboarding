package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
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
    new ApplicationContextRunner()
        .withInitializer(ctx->ctx.getEnvironment().getPropertySources().addFirst(
            new SystemEnvironmentPropertySource("deployment",variables)))
        .withUserConfiguration(MinioManagedFileStagingStore.class,ManagedFileContentInspector.class)
        .run(ctx->{assertThat(ctx).hasNotFailed();assertThat(ctx).hasSingleBean(MinioManagedFileStagingStore.class);});
  }

  @Test void rejectsNonManagedReferencesBeforeMinioAccess(){
    var minio=mock(MinioClient.class);
    var storage=new MinioManagedFileStagingStore(minio,"ouf-managed-files",new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()));
    assertThatThrownBy(()->storage.get("object://other-bucket/file.csv"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reference");
    assertThatThrownBy(()->storage.get("object://managed-files/../../secret"))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(minio);
  }

  @Test void deletesOnlyItsOwnObjectAndReportsAFailure() throws Exception {
    var minio=mock(MinioClient.class);
    var storage=new MinioManagedFileStagingStore(minio,"ouf-managed-files",new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()));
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
    var storage=new MinioManagedFileStagingStore(minio,"ouf-managed-files",new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()));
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
    var storage=new MinioManagedFileStagingStore(minio,"ouf-managed-files",new ManagedFileContentInspector(new org.springframework.mock.env.MockEnvironment()));
    assertThatThrownBy(()->storage.put(new ByteArrayInputStream(new byte[1]),10*1024*1024+1L,"text/csv"))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class).hasMessageContaining("csv.max-bytes");
    verifyNoInteractions(minio);
  }
}
