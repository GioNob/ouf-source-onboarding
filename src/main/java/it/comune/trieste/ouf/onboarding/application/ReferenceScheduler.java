package it.comune.trieste.ouf.onboarding.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import java.util.concurrent.atomic.AtomicBoolean;

/** Keep the module startup barrier and leave its control scheduler free during private HTTP calls. */
@Component
@ConditionalOnProperty(name={"ouf.onboarding.row-model.references-enabled","ouf.onboarding.row-model.enabled",
    "ouf.onboarding.row-model.v2-enabled"},havingValue="true")
final class ReferenceScheduler {
  private final ReferenceDelivery delivery;
  private final AtomicBoolean running=new AtomicBoolean();

  ReferenceScheduler(ReferenceDelivery delivery) { this.delivery=delivery; }

  @Scheduled(fixedDelay=2000)
  void tick() {
    if(!running.compareAndSet(false,true)) return;
    Thread.ofVirtual().name("reference-delivery").start(()->{
      try { delivery.drain(); }
      finally { running.set(false); }
    });
  }
}
