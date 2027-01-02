package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * An approved candidate without the digests of its rows, which are nearly all of it and serve only UDP and Ingestion.
 * Every request asks the database which text is stored now: the text is read again only when that one is unknown.
 */
final class RowCsvFrozen implements RowCsvReadings.Held {
  /**
   * Which text the candidate is. The database never changes a large text in place: another one gets another number, and
   * a change of the other columns leaves it as it is. So it is known without reading the text. A short text is stored
   * with its row and has no number: then it is its digest. Who uses the content still compares its own digest with the
   * facts of the execution, so a number cannot stand for a content that was not approved.
   */
  static final String VERSION="""
      coalesce('stored:'||pg_column_toast_chunk_id(x.candidate),
        'sha256:'||encode(sha256(convert_to(x.candidate,'UTF8')),'hex')) candidate_version
      """;

  /** Every column of csv_execution but the candidate, and its version. */
  static final String COLUMNS="""
      x.practice_id,x.challenge_id,x.publication_id,x.phase,x.started_at,x.next_at,x.attempts,x.fence,x.lease_until,x.incident,
      x.facts,x.binding,x.proofs,x.scope_hash,x.request_body,x.pair,x.receipt_id,x.observed_head,x.visible_head,
      x.ingestion_run_id,x.failures,x.routes_binding,x.waiting_since,x.waiting_reason,x.renew_at,x.renew_failures,
      x.renew_bundle,x.renew_version,x.lot_notice,x.proof_generation,x.reissue,x.technical,x.reader_claim,x.visible_at,
      """+VERSION;

  record Key(UUID practice,String version) implements RowCsvReadings.Key {
    @Override public UUID owner() { return practice; }
  }

  /** What a request uses. The digests and the rows are those of the whole candidate. */
  record View(String hash,String evidenceHash,int rows,ObjectNode document) {
    static View of(ObjectNode candidate) {
      return new View(RowJson.hash(candidate),RowJson.hash(candidate.required("evidence")),
          candidate.at("/asset/rows").asInt(candidate.at("/asset/rowGroups").size()),candidate);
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

  static Key key(Map<String,Object> row) { return new Key((UUID)row.get("practice_id"),(String)row.get("candidate_version")); }

  static View view(JdbcClient db,RowCsvReadings readings,Map<String,Object> row) {
    // A row read with its candidate needs no other reading.
    if (row.get("candidate") instanceof String text) return View.of(parseFile(text));
    var key=key(row);
    return readings.read(key,RowCsvFrozen.class,()->new RowCsvFrozen(whole(db,key))).view();
  }

  /** The whole candidate of that version. */
  static ObjectNode whole(JdbcClient db,Key key) {
    var row=db.sql("select x.practice_id,x.candidate,"+VERSION+" from ouf_onboarding.csv_execution x where x.practice_id=:p")
        .param("p",key.practice).query().listOfRows().stream().findFirst().orElseThrow(SecurityException::new);
    if (!(row.get("candidate") instanceof String text) || !key(row).equals(key)) throw RowCsvExecution.pending();
    return parseFile(text);
  }
}
