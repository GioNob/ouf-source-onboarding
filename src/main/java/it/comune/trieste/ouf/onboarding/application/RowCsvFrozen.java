package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * An approved candidate without the digests of its rows, which are nearly all of it and serve only UDP and Ingestion.
 * The database computes the digest of the whole text at every request: the text is read again only when that is unknown.
 */
final class RowCsvFrozen implements RowCsvReadings.Held {
  /** Every column of csv_execution but the candidate, and the digest of its text. */
  static final String COLUMNS="""
      x.practice_id,x.challenge_id,x.publication_id,x.phase,x.started_at,x.next_at,x.attempts,x.fence,x.lease_until,x.incident,
      x.facts,x.binding,x.proofs,x.scope_hash,x.request_body,x.pair,x.receipt_id,x.observed_head,x.visible_head,
      x.ingestion_run_id,x.failures,x.routes_binding,x.waiting_since,x.waiting_reason,x.renew_at,x.renew_failures,
      x.renew_bundle,x.renew_version,x.lot_notice,x.proof_generation,x.reissue,x.technical,x.reader_claim,
      'sha256:'||encode(sha256(convert_to(x.candidate,'UTF8')),'hex') candidate_digest
      """;

  record Key(UUID practice,String text) implements RowCsvReadings.Key {
    @Override public UUID owner() { return practice; }
  }

  /** What a request uses. The digests and the rows are those of the whole candidate. */
  record View(String hash,String evidenceHash,int rows,ObjectNode document) {
    static View of(ObjectNode candidate) {
      return new View(RowJson.hash(candidate),RowJson.hash(candidate.required("evidence")),
          candidate.at("/asset/rowGroups").size(),candidate);
    }
  }

  private final String hash,evidenceHash;
  private final int rows;
  private final byte[] document;

  RowCsvFrozen(ObjectNode candidate) {
    var whole=View.of(candidate);
    hash=whole.hash;
    evidenceHash=whole.evidenceHash;
    rows=whole.rows;
    var kept=candidate.objectNode().setAll(candidate);
    if (candidate.path("asset") instanceof ObjectNode asset)
      ((ObjectNode)kept).set("asset",asset.deepCopy().without(List.of("rowHashes","rowGroups")));
    document=canonical(kept).getBytes(StandardCharsets.UTF_8);
  }

  View view() {
    try { return new View(hash,evidenceHash,rows,(ObjectNode)JSON.readTree(document)); }
    catch (IOException impossible) { throw new UncheckedIOException(impossible); }
  }

  @Override public long bytes() { return document.length; }
  @Override public boolean values() { return false; }

  static String digest(Map<String,Object> row) {
    return row.get("candidate") instanceof String text?RowCsv.digest(text.getBytes(StandardCharsets.UTF_8)):(String)row.get("candidate_digest");
  }

  static View view(JdbcClient db,RowCsvReadings readings,Map<String,Object> row) {
    if (row.get("candidate") instanceof String text) return View.of(parseFile(text));
    var key=new Key((UUID)row.get("practice_id"),digest(row));
    return readings.read(key,RowCsvFrozen.class,()->new RowCsvFrozen(whole(db,key))).view();
  }

  /** The exact candidate of that digest. */
  static ObjectNode whole(JdbcClient db,Key key) {
    var text=db.sql("select candidate from ouf_onboarding.csv_execution where practice_id=:p").param("p",key.practice)
        .query(String.class).optional().orElseThrow(SecurityException::new);
    if (!RowCsv.digest(text.getBytes(StandardCharsets.UTF_8)).equals(key.text)) throw RowCsvExecution.pending();
    return parseFile(text);
  }
}
