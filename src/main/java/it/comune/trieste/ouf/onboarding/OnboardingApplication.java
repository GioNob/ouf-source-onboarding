package it.comune.trieste.ouf.onboarding;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class OnboardingApplication {
  public static void main(String[] args) {
    if(args.length>0 && ("esporta".equals(args[0]) || "importa".equals(args[0]))) {
      it.comune.trieste.ouf.onboarding.application.VisibilityRecovery.run(args);
      return;
    }
    SpringApplication.run(OnboardingApplication.class,args);
  }
}
