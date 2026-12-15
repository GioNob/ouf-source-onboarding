package it.comune.trieste.ouf.onboarding.authorization;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ouf.authorization.analysis-mandate.enabled", havingValue = "true")
@ConditionalOnProperty(name = "ouf.authorization.analysis-mandate.mode", havingValue = "LOCAL")
class LocalMandateConfiguration {
  @Bean
  KeycloakMandateIam mandateIam(AnalysisMandateSettings settings, ObjectMapper json, SslBundles ssl) {
    return new KeycloakMandateIam(settings, json, ssl);
  }

  @Bean
  LocalMandateRights localMandateRights(AnalysisMandateSettings settings, MandateIam iam,
      BeanFactory beans, AuthorizationPolicyRegistry policies, CanonicalHash hashes) {
    var config = settings.local();
    MandateClock.Probe probe = "kernel".equals(config.probe())
        ? new KernelClockProbe(settings.clockSkewMs()) : beans.getBean(config.probe(), MandateClock.Probe.class);
    var clock = new MandateClock(System::currentTimeMillis, System::nanoTime, probe,
        settings.clockSkewMs(), config.freshnessMs());
    return new LocalMandateRights(settings, iam, clock, policies, hashes);
  }

}
