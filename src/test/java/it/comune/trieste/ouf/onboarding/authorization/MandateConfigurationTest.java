package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;
import static org.assertj.core.api.Assertions.*;

import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

class MandateConfigurationTest {
  @Configuration(proxyBeanMethods=false)
  @EnableConfigurationProperties(AnalysisMandateSettings.class)
  @Import({CsvDraftRule.class, CsvExecutionRule.class, AnalysisMandateRights.class, LocalMandateConfiguration.class})
  static class Config {}

  @Test void onlyOneCompletePathCanStart(@TempDir Path temp) throws Exception {
    var ssl = mock(SslBundles.class,RETURNS_DEEP_STUBS);
    when(ssl.getBundle("trust").createSslContext()).thenReturn(SSLContext.getDefault());
    var secret = Files.writeString(temp.resolve("synthetic"),"fixture");
    String prefix = "ouf.authorization.analysis-mandate.";
    String local = prefix+"local.";
    String iam = local+"keycloak.";
    var base = new ApplicationContextRunner().withUserConfiguration(Config.class)
        .withBean(SslBundles.class,()->ssl).withBean(ObjectMapper.class, ObjectMapper::new)
        .withBean(CanonicalHash.class,()->new CanonicalHash(new ObjectMapper()))
        .withBean(CsvRowAuthority.class,()->mock(CsvRowAuthority.class))
        .withBean(AuthorizationPolicyRegistry.class,()->mock(AuthorizationPolicyRegistry.class))
        .withPropertyValues(prefix+"enabled=true",prefix+"installation=site",prefix+"issuer=https://iam/realms/realm",
            prefix+"mcp-workload=mcp",prefix+"ths-client=ths",prefix+"gateway-cert-sha256="+"a".repeat(64));
    var external = base.withPropertyValues(prefix+"rights-uri=https://rights",prefix+"rights-ssl-bundle=trust");
    external.run(c -> assertThat(c).hasSingleBean(AnalysisMandateRights.class).doesNotHaveBean(MandateIam.class));
    base.run(c -> assertThat(c).hasFailed());
    external.withPropertyValues(local+"tenant=city").run(c -> assertThat(c).hasFailed());
    base.withPropertyValues(prefix+"mode=LOCAL").run(c -> assertThat(c).hasFailed());
    var complete = base.withPropertyValues(prefix+"mode=LOCAL",local+"tenant=city",local+"plan-client=plan",
        local+"audience=aud",local+"operator-role=operator",local+"revoke-scope=revoke",local+"freshness-ms=10000",
        iam+"realm=realm",iam+"token-uri=https://iam/realms/realm/token",iam+"introspection-uri=https://iam/realms/realm/introspect",
        iam+"users-uri=https://iam/admin/realms/realm/users",iam+"client-id=reader",iam+"secret-file="+secret,
        iam+"ssl-bundle=trust",iam+"tenant-attribute=tenant",iam+"actor-attribute=kind",
        iam+"tenant-claim=tenant",iam+"timeout-ms=2000",iam+"max-bytes=16384");
    complete.run(c -> assertThat(c).hasSingleBean(MandateAuthority.class).hasSingleBean(KeycloakMandateIam.class)
        .doesNotHaveBean(AnalysisMandateRights.class));
    complete.withPropertyValues(prefix+"rights-uri=https://rights").run(c -> assertThat(c).hasFailed());
    complete.withPropertyValues(iam+"token-uri=http://iam/realms/realm/token").run(c -> assertThat(c).hasFailed());
    complete.withPropertyValues(iam+"timeout-ms=0").run(c -> assertThat(c).hasFailed());
    complete.withPropertyValues(local+"probe=unknown").run(c -> assertThat(c).hasFailed());
    complete.withPropertyValues(iam+"scopes-attribute=tenant").run(c -> assertThat(c).hasFailed());
    complete.withPropertyValues(iam+"scopes-attribute=scopes").run(c -> assertThat(c).hasNotFailed());
    complete.withPropertyValues(iam+"client-id=mcp").run(c -> assertThat(c).hasFailed());
  }

  @Test void synchronizationEvidenceIsBoundedAndNeverAssumed() {
    var probe = new KernelClockProbe(2000);
    String sample = "  maxerror: 2000000\n    status: 8193\nreturn value: 0 (clock synchronized)\n";
    assertThat(probe.accepts(sample)).isTrue();
    // Actual output of adjtimex 1.29-12build1 as UID 10003 on a disciplined kernel: no return value line.
    String actual = """
                 mode: 0
               offset: 0
            frequency: -1732245
             maxerror: 2304
             esterror: 163
               status: 0
        time_constant: 2
            precision: 1
            tolerance: 32768000
                 tick: 10001
             raw time:  1797353520s 13082us = 1797353520.013082
        """;
    assertThat(probe.accepts(actual)).isTrue();
    assertThat(probe.accepts(actual.replace("status: 0","status: 64"))).isFalse();
    assertThat(probe.accepts(actual+" return value = 5\n")).isFalse();
    assertThat(probe.accepts(actual+" return value = 1\n")).isTrue();
    assertThat(probe.accepts(actual.replace("maxerror: 2304\n",""))).isFalse();
    for (String invalid : java.util.List.of("",sample.repeat(2),sample.replace("8193","64"),
        sample.replace("8193","4096"),sample.replace("2000000","2000001"),sample.replace("2000000","-1"),
        sample.replace("0 (","5 ("),sample.replace("status","unknown"),sample.replace("8193","0".repeat(10)+"x"))) {
      assertThat(probe.accepts(invalid)).isFalse();
    }
  }
}
