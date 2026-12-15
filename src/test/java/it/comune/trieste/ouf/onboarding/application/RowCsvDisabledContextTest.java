package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.assertThat;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationRuntimeSynchronizer;
import it.comune.trieste.ouf.onboarding.authorization.ReleaseCapabilityRegistration;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(properties={"ouf.onboarding.row-model.csv-resume-initial-ms=3600000","spring.flyway.enabled=false","spring.sql.init.mode=never",
    "ouf.onboarding.row-model.enabled=false","ouf.onboarding.row-model.v2-enabled=false"})
class RowCsvDisabledContextTest {
  @MockitoBean DataSource dataSource;
  @MockitoBean ProtectedLogExportWorker logExport;
  @MockitoBean AuthorizationRuntimeSynchronizer synchronizer;
  @MockitoBean ReleaseCapabilityRegistration registration;

  @Test void historicalOnly(@Autowired ApplicationContext context) {
    assertThat(context.getBeansOfType(RowCsvExecution.class)).isEmpty();
    assertThat(context.getBeansOfType(RowCsvPractice.class)).isEmpty();
    assertThat(context.getBeansOfType(RowControlGateway.class)).isEmpty();
    assertThat(context.getBean(ManagedOnboardingReviewService.class)).isNotNull();
  }
}
