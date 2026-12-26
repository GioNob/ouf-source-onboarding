package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.Configured;
import java.util.TreeMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Which functions are waiting for a file of the installation, or have a wrong one. It is told by name only, without a
 * path. The service itself stays up: nobody has to restart it, and the other functions work.
 */
@Component("configurationHealthIndicator")
class ConfigurationHealth implements HealthIndicator {
  private final ObjectProvider<Configured.Owner> owners;

  ConfigurationHealth(ObjectProvider<Configured.Owner> owners) {
    this.owners=owners;
  }

  @Override public Health health() {
    var functions=new TreeMap<String,Configured.State>();
    owners.forEach(owner->owner.configured().forEach(needed->functions.merge(needed.function(),needed.state(),
        (one,other)->one.compareTo(other)>=0?one:other)));
    var worst=functions.values().stream().max(Configured.State::compareTo).orElse(Configured.State.READY);
    var health=worst==Configured.State.READY?Health.up():Health.status(worst.name());
    functions.forEach((name,state)->health.withDetail(name,state.name()));
    return health.build();
  }
}
