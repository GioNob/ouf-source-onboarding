package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * The most this installation accepts in one CSV file. Every step of its path asks here.
 * The limits hold when a file comes in. A practice already open is bound to the counts of its own
 * file and to the ceilings, so a lower limit never stops what was already accepted.
 */
@Component
public record CsvLimits(int maxRows,int maxBytes,int maxCells) {
  public static final int TYPED_COLUMNS=512;
  /** The highest values that can be configured. */
  public static final int ROWS=1_000_000, BYTES=100<<20, CELLS=20_000_000;
  /** The values of an installation that configures nothing. */
  static final CsvLimits DEFAULT=new CsvLimits(10_000,10<<20,2_000_000);

  @Autowired public CsvLimits(Environment env) {
    this(CsvChainRows.of(env).effective(),
        env.getProperty("ouf.onboarding.files.csv.max-bytes",Integer.class,DEFAULT.maxBytes),
        env.getProperty("ouf.onboarding.row-model.csv-max-cells",Integer.class,DEFAULT.maxCells));
  }

  public CsvLimits {
    if (maxRows<1 || maxRows>ROWS) throw new IllegalArgumentException("csv-max-rows");
    if (maxBytes<1 || maxBytes>BYTES) throw new IllegalArgumentException("csv.max-bytes");
    if (maxCells<1 || maxCells>CELLS) throw new IllegalArgumentException("csv-max-cells");
  }

  /** The reason reaches the person who loads the file: numbers only, never content. */
  void check(long rows,long columns) {
    String reason=rejection(rows,columns);
    if (reason!=null) throw new IllegalArgumentException(reason);
  }

  public String rejection(long rows,long columns) {
    if (rows>maxRows) return refusal(rows,"righe",maxRows);
    if (rows*columns>maxCells) return refusal(rows*columns,"celle, contate come righe per colonne",maxCells);
    return null;
  }

  private static final String ADVICE="Dividilo in file più piccoli e caricali uno alla volta, oppure chiedi all'amministratore di aumentare il limite.";

  private static String refusal(long count,String unit,int limit) {
    return String.format(Locale.ITALY,
        "Il file CSV ha %,d %s, ma questa installazione ne accetta al massimo %,d. ",count,unit,limit)+ADVICE;
  }

  public static boolean refused(String detail) {
    return detail!=null && detail.matches(
        "Il file CSV ha [0-9.]{1,15} (righe|celle, contate come righe per colonne), ma questa installazione ne accetta al massimo [0-9.]{1,10}[.] "+java.util.regex.Pattern.quote(ADVICE));
  }

  /** The answer to the request that brings such a file. */
  static DomainFailure failure(IllegalArgumentException refused) {
    return failure(refused.getMessage());
  }

  static DomainFailure failure(String reason) {
    return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_FILE_LIMIT_EXCEEDED",reason,Map.of("limit","csv.counts"));
  }

  /** Whether an already accepted file has counts that this software can still handle. */
  static boolean readable(long rows,long columns) { return rows>0 && rows<=ROWS && rows*columns<=CELLS; }
}
