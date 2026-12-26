package it.comune.trieste.ouf.onboarding.application;

import java.util.Map;
import org.slf4j.*;
import org.springframework.boot.actuate.info.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Tells the administrator, at startup and in /actuator/info, which rows are in force and which module lowers them. */
@Component
class CsvChainRowsReport implements InfoContributor {
  private static final Logger LOG=LoggerFactory.getLogger(CsvChainRowsReport.class);
  private final CsvChainRows chain;

  CsvChainRowsReport(Environment env) {
    chain=CsvChainRows.of(env);
    if (chain.effective()<chain.own())
      LOG.warn("CSV_MAX_ROWS_DIFFERENT effective={} modules={} action=SET_ONE_VALUE",chain.effective(),chain.modules());
    else LOG.info("CSV_MAX_ROWS effective={} state={} modules={}",chain.effective(),chain.state(),chain.modules());
  }

  @Override public void contribute(Info.Builder builder) {
    builder.withDetail("csvMaxRows",Map.of("effective",chain.effective(),"state",chain.state(),"modules",chain.modules()));
  }
}
