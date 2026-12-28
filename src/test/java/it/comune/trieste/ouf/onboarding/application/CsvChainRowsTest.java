package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.test.system.*;
import org.springframework.mock.env.MockEnvironment;

@ExtendWith(OutputCaptureExtension.class)
class CsvChainRowsTest {
  private static MockEnvironment installed(int own,String others) {
    return new MockEnvironment().withProperty(CsvChainRows.OWN,Integer.toString(own)).withProperty(CsvChainRows.OTHERS,others);
  }

  private static byte[] file(int rows) { return ("name\n"+"a\n".repeat(rows)).getBytes(); }

  /** The file is refused when it is loaded, before any approval, with its rows, the maximum and what to do. */
  @Test void aFileThatAnotherModuleWouldRefuseIsRefusedWhenItIsLoaded() {
    var inspector=new ManagedFileContentInspector(installed(100,"gateway=40,ingestion=100,udp=50"));
    var csv=inspector.requireFormat("text/csv");
    assertThatThrownBy(()->inspector.verify(csv,file(41))).isInstanceOfSatisfying(DomainFailure.class,f->{
      assertThat(f.status().value()).isEqualTo(422);
      assertThat(f.getMessage()).contains("41 righe","al massimo 40","Dividilo in file più piccoli");
    });
    assertThatCode(()->inspector.verify(csv,file(40))).doesNotThrowAnyException();
  }

  @Test void theAdministratorSeesWhichModuleLowersTheMaximum(CapturedOutput output) {
    var info=new Info.Builder();
    new CsvChainRowsReport(installed(146800,"gateway=146800,udp=10000")).contribute(info);
    assertThat(output).contains("CSV_MAX_ROWS_DIFFERENT effective=10000").contains("udp=10000","ingestion=NOT_DECLARED");
    assertThat(info.build().get("csvMaxRows")).isEqualTo(Map.of("effective",10000,"state","DIFFERENT",
        "modules",Map.of("onboarding",146800,"gateway",146800,"udp",10000,"ingestion","NOT_DECLARED")));
  }

  @Test void oneValueEverywhereIsAlignedAndAnUndeclaredModuleIsNotGuessed() {
    assertThat(CsvChainRows.of(installed(146800,"gateway=146800, ingestion=146800, udp=146800")).state()).isEqualTo("ALIGNED");
    var alone=CsvChainRows.of(new MockEnvironment());
    assertThat(alone.effective()).isEqualTo(10000);
    assertThat(alone.state()).isEqualTo("INCOMPLETE");
    // A module that admits more is reported, and lowers nothing.
    var more=CsvChainRows.of(installed(10000,"gateway=10000,ingestion=100000,udp=10000"));
    assertThat(more.effective()).isEqualTo(10000);
    assertThat(more.state()).isEqualTo("DIFFERENT");
  }

  @ParameterizedTest @ValueSource(strings={"gateway","gateway=0","gateway=-1","other=5","gateway=5,gateway=6","gateway=5,","GATEWAY=5"})
  void aValueThatCannotBeReadStopsTheStartup(String others) {
    assertThatThrownBy(()->new CsvLimits(installed(10000,others))).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(CsvChainRows.OTHERS);
  }
}
