package it.comune.trieste.ouf.onboarding.application;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class ReviewCardLifetimeTest {
  @Test void allReviewWritersUseTheSameEightHourDefault() {
    var configuration = ReviewCardLifetime.PROPERTY;
    assertThat(OnboardingService.class.getConstructors()[0].getParameters())
        .anyMatch(parameter -> parameter.isAnnotationPresent(Value.class)
            && configuration.equals(parameter.getAnnotation(Value.class).value()));
    assertThat(RowCsvPractice.class.getDeclaredFields())
        .anyMatch(field -> field.isAnnotationPresent(Value.class)
            && configuration.equals(field.getAnnotation(Value.class).value()));
    assertThat(RowModelService.class.getDeclaredConstructors()[0].getParameters())
        .anyMatch(parameter -> parameter.isAnnotationPresent(Value.class)
            && configuration.equals(parameter.getAnnotation(Value.class).value()));
  }

  @Test void existingSettingIsUsedUnlessTheNewSettingOverridesIt() throws Exception {
    var properties=new StandardEnvironment().getPropertySources();
    for (var yaml:new YamlPropertySourceLoader().load("application",new ClassPathResource("application.yml")))
      properties.addLast(yaml);
    var resolver=new org.springframework.core.env.PropertySourcesPropertyResolver(properties);
    assertThat(resolver.resolveRequiredPlaceholders(ReviewCardLifetime.PROPERTY)).isEqualTo("PT8H");
    properties.addFirst(new MapPropertySource("legacy",Map.of("ouf.onboarding.approval-challenge-ttl","PT2H")));
    assertThat(resolver.resolveRequiredPlaceholders(ReviewCardLifetime.PROPERTY)).isEqualTo("PT2H");
    properties.addFirst(new MapPropertySource("current",Map.of("ouf.onboarding.review-card-ttl","PT3H")));
    assertThat(resolver.resolveRequiredPlaceholders(ReviewCardLifetime.PROPERTY)).isEqualTo("PT3H");
    properties.remove("current");
    properties.replace("legacy",new MapPropertySource("legacy",Map.of("ouf.onboarding.approval-challenge-ttl","PT9H")));
    assertThatIllegalArgumentException().isThrownBy(()->ReviewCardLifetime.checked(
        Duration.parse(resolver.resolveRequiredPlaceholders(ReviewCardLifetime.PROPERTY))));
  }

  @Test void defaultIsAHardCeilingAndShorterLifetimesAreSupported() {
    assertThat(ReviewCardLifetime.checked(Duration.ofHours(8))).isEqualTo(Duration.ofHours(8));
    assertThat(ReviewCardLifetime.checked(Duration.ofHours(2))).isEqualTo(Duration.ofHours(2));
    for (var invalid : new Duration[]{Duration.ZERO, Duration.ofSeconds(-1), Duration.ofHours(8).plusSeconds(1)})
      assertThatIllegalArgumentException().isThrownBy(() -> ReviewCardLifetime.checked(invalid));
    assertThatIllegalArgumentException().isThrownBy(() ->
        new RowModelService(null,null,null,null,null,null,false,Duration.ofHours(9),""));
  }
}
