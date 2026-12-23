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
    "ouf.onboarding.row-model.enabled=true","ouf.onboarding.row-model.v2-enabled=true",
    "ouf.onboarding.row-control.csv-gateway-cert-sha256=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"})
class RowCsvContextTest {
  @MockitoBean DataSource dataSource;
  @MockitoBean ProtectedLogExportWorker logExport;
  @MockitoBean AuthorizationRuntimeSynchronizer synchronizer;
  @MockitoBean ReleaseCapabilityRegistration registration;

  @Test void csvAndApiReviewsStartTogether(@Autowired ApplicationContext context) {
    assertThat(context.getBean(org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor.class)
        .getScheduledTasks()).anyMatch(task->task.toString().contains("RowCsvPractice.resume"));
    assertThat(context.getBean(RowCsvPractice.class).typedEnabled()).isFalse();
    assertThat(context.getBean(RowSemantic.class).codesEnabled()).isFalse();
    assertThat(context.getBean(RowSemantic.class).jointEnabled()).isFalse();
    assertThat(context.getBean(RowSemantic.class).thirdEnabled()).isFalse();
    assertThat(context.getBeansOfType(CodelistV3.class)).isEmpty();
    for (var component : java.util.List.of(ManagedOnboardingReviewService.class, RowCsvPractice.class,
        RowModelArchive.class, SourceApiConversation.class, RowCsvExecution.class,
        it.comune.trieste.ouf.onboarding.authorization.RowAuthority.class))
      assertThat(context.getBean(component)).isNotNull();
  }
}
