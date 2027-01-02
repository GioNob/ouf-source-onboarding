package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CertificateSettingsTest {
  static final String ROWS="""
      {"gateway":"managed","ca":"watch","storage":{"days":60,"advance":14},"storage-ca":{"days":365,"advance":90},
       "r3-provider":"managed","r3-southbound":"managed"}
      """;
  private final ObjectMapper json=new ObjectMapper();

  @ParameterizedTest
  @ValueSource(strings={"""
      {"hourUTC":0,"windowStartUTC":23,"frequencyMinutes":15,"windowHours":1,"days":14,"advance":7,
       "alerts":[1,7],"retryMinutes":[15,360]}
      ""","""
      {"hourUTC":23,"windowStartUTC":0,"frequencyMinutes":1440,"windowHours":24,"days":89,"advance":88,
       "alerts":[1,2,3,4,5,6,7,365],"retryMinutes":[15,16,17,18,19,20,21,360]}
      """})
  void valid(String defaults) throws Exception {
    new CertificateSettings(null,null,json,ROWS,"").validate(json.readTree(
        "{\"defaults\":"+defaults+",\"rows\":{\"gateway\":{\"days\":90,\"advance\":89}}}"));
  }

  @ParameterizedTest
  @ValueSource(strings={"'hourUTC':24","'windowStartUTC':-1","'windowHours':25","'frequencyMinutes':16",
      "'frequencyMinutes':1455","'frequencyMinutes':0","'days':13","'days':91","'days':30","'advance':6",
      "'advance':90","'advance':30.0","'advance':'10'","'alerts':[1,6]","'alerts':[1,366]","'alerts':[0,7]",
      "'alerts':[7,7]","'alerts':[8,7]","'alerts':[7]","'alerts':[1,2,3,4,5,6,7,8,9]",
      "'retryMinutes':[14,30]","'retryMinutes':[30,361]","'retryMinutes':[15,15]","'retryMinutes':15","'path':1"})
  void limits(String fields) throws Exception {
    invalid("{'defaults':{"+fields+"},'rows':{}}");
  }

  @ParameterizedTest
  @ValueSource(strings={"'unknown':{}","'ca':{'days':60}","'storage-ca':{'advance':30}","'gateway':{'days':30}",
      "'storage':{'days':90}","'storage':{'hourUTC':3}","'r3-provider':{'days':80}","'r3-southbound':{'retryMinutes':[15,30]}"})
  void exceptions(String fields) throws Exception {
    invalid("{'defaults':{},'rows':{"+fields+"}}");
  }

  private void invalid(String input) throws Exception {
    var service=new CertificateSettings(null,null,json,ROWS,"");
    var value=json.readTree(input.replace("'","\""));
    assertThatThrownBy(()->service.validate(value)).isInstanceOfSatisfying(DomainFailure.class,
        error->assertThat(error.status().value()).isEqualTo(422));
  }

  @Test void onlyPublicStatus(@TempDir Path temp) throws Exception {
    var report=temp.resolve("scadenze.json");
    var service=new CertificateSettings(null,null,json,ROWS,report.toString());
    assertThat(service.observations()).isEmpty();
    Files.writeString(report,"""
        {"checkedAt":"2026-12-01T10:00:00+01:00","journal":"private","items":{
          "gateway":{"until":"2027-01-01T00:00:00Z","level":30,"owner":"private"},
          "ca":{"phase":"in attesa","level":"da verificare","until":null},"private":{}}}
        """);
    assertThat(service.observations().toString()).contains("2026-12-01T09:00:00Z","In scadenza","In attesa","2027-01-01")
        .doesNotContain("private","journal","owner");
    Files.writeString(report,"{");
    assertThat(service.observations()).isEmpty();
  }
}
