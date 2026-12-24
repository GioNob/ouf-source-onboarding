package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * What the file says to the compiler of one verified model: the digests of the rows and their groups.
 * Values, keys and readers are already checked. The person's decision is added later, by the compiler.
 */
final class RowCsvChecked implements RowCsvReadings.Held {
  /** The model has the source, with the digest of the file, and every rule applied to the rows. */
  record Key(UUID practice,String staging,String model,String proofs,RowCsvReaderProofs.PartialRule rule,boolean local)
      implements RowCsvReadings.Key {
    @Override public UUID owner() { return practice; }
  }

  private final byte[] asset;
  private final int size;

  RowCsvChecked(ObjectNode asset,int size) {
    this.asset=canonical(asset).getBytes(StandardCharsets.UTF_8);
    this.size=size;
  }

  static Key key(RowCsvCompiler.Approval a,boolean local) {
    return new Key(a.practice(),a.staging(),hash(a.model()),a.proofHash(),a.partialRule(),local);
  }

  /** Whether these bytes are still the ones the model was verified on. */
  static boolean same(JsonNode model,byte[] raw) {
    try {
      var digest=java.security.MessageDigest.getInstance("SHA-256").digest(raw);
      return ("sha256:"+java.util.HexFormat.of().formatHex(digest)).equals(model.at("/source/observed/fileHash").textValue());
    } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }

  ObjectNode asset() {
    try { return (ObjectNode)JSON.readTree(asset); }
    catch (IOException impossible) { throw new UncheckedIOException(impossible); }
  }

  int size() { return size; }

  @Override public long bytes() { return asset.length; }
  @Override public boolean values() { return false; }
}
