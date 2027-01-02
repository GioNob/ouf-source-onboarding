package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
final class DistinctValuesCursors implements Configured.Owner {
  private static final byte VERSION = 1;
  private static final int PAYLOAD_BYTES = 1 + 3 * Integer.BYTES + Long.BYTES;
  private static final int TOKEN_BYTES = PAYLOAD_BYTES + 32;
  private static final int TOKEN_CHARS = (TOKEN_BYTES * 8 + 5) / 6;
  private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

  record Scope(String tenant, String subject, UUID asset, UUID profile, String schemaHash) {}
  record Position(int layer, int column, int offset, long expiresAt) {}

  private final ObjectMapper json;
  private final Configured<SecretKeySpec> key;
  private final Clock clock;
  private final Duration ttl;

  @Autowired
  DistinctValuesCursors(ObjectMapper json,
      @Value("${ouf.onboarding.preview.cursor-key-file:}") String keyFile,
      @Value("${ouf.onboarding.preview.cursor-ttl:PT15M}") Duration ttl) {
    this(json, keyFile.isBlank() ? fixed(randomKey())
        : Configured.each("PREVIEW_PAGES", () -> loadKey(Path.of(keyFile))), Clock.systemUTC(), ttl);
  }

  DistinctValuesCursors(ObjectMapper json, byte[] key, Clock clock, Duration ttl) {
    this(json, fixed(key), clock, ttl);
  }

  private DistinctValuesCursors(ObjectMapper json, Configured<SecretKeySpec> key, Clock clock, Duration ttl) {
    if (ttl.compareTo(Duration.ofSeconds(1)) < 0) throw new IllegalArgumentException("Preview cursor TTL must be at least one second");
    this.json = json;
    this.key = key;
    this.clock = clock;
    this.ttl = ttl;
  }

  @Override public List<Configured<?>> configured() {
    return List.of(key);
  }

  long deadline() {
    return clock.instant().plus(ttl).getEpochSecond();
  }

  String issue(Scope scope, Position position) {
    ByteBuffer token = ByteBuffer.allocate(TOKEN_BYTES);
    token.put(VERSION).putInt(position.layer()).putInt(position.column())
        .putInt(position.offset()).putLong(position.expiresAt());
    token.put(signature(token.array(), scope));
    return ENCODER.encodeToString(token.array());
  }

  Position verify(String cursor, Scope scope) {
    if (cursor == null || cursor.length() != TOKEN_CHARS) throw invalid();
    byte[] token;
    try {
      token = DECODER.decode(cursor);
    } catch (IllegalArgumentException failure) {
      throw invalid();
    }
    if (token.length != TOKEN_BYTES || !ENCODER.encodeToString(token).equals(cursor)
        || token[0] != VERSION || !MessageDigest.isEqual(signature(token, scope),
            Arrays.copyOfRange(token, PAYLOAD_BYTES, TOKEN_BYTES))) throw invalid();
    ByteBuffer payload = ByteBuffer.wrap(token, 1, PAYLOAD_BYTES - 1);
    var position = new Position(payload.getInt(), payload.getInt(), payload.getInt(), payload.getLong());
    if (position.expiresAt() <= clock.instant().getEpochSecond()) throw invalid();
    return position;
  }

  static DomainFailure invalid() {
    return new DomainFailure(HttpStatus.BAD_REQUEST, "ONB_DISTINCT_VALUES_CURSOR_INVALID",
        "Invalid or expired distinct values cursor");
  }

  // Other keysets share verification, key and lifetime but never the preview wire format.
  // The THS contract allows 500 base64url characters: 375 bytes minus version, expiry and MAC.
  String issueKeyset(Object scope,String position) {
    byte[] value=position.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if(value.length>334) throw new IllegalArgumentException("Invalid page position");
    var token=ByteBuffer.allocate(1+Long.BYTES+value.length+32);
    token.put((byte)2).putLong(deadline()).put(value);
    token.put(signature(token.array(),token.position(),scope));
    return ENCODER.encodeToString(token.array());
  }

  String verifyKeyset(Object scope,String cursor) {
    if(cursor.length()>500) throw new IllegalArgumentException();
    byte[] token=DECODER.decode(cursor);
    int end=token.length-32;
    if(end<=9 || token[0]!=2 || !ENCODER.encodeToString(token).equals(cursor)
        || !MessageDigest.isEqual(signature(token,end,scope),Arrays.copyOfRange(token,end,token.length))
        || ByteBuffer.wrap(token).getLong(1)<=clock.instant().getEpochSecond()) throw new IllegalArgumentException();
    return new String(token,9,end-9,java.nio.charset.StandardCharsets.UTF_8);
  }

  private byte[] signature(byte[] token, Scope scope) {
    return signature(token,PAYLOAD_BYTES,scope);
  }

  private byte[] signature(byte[] token,int length,Object scope) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(key.get());
      mac.update(token, 0, length);
      return mac.doFinal(json.writeValueAsBytes(scope));
    } catch (GeneralSecurityException | JsonProcessingException failure) {
      throw new IllegalStateException("Distinct values cursor verification unavailable", failure);
    }
  }

  private static Configured<SecretKeySpec> fixed(byte[] key) {
    var known = new SecretKeySpec(key, "HmacSHA256");
    return Configured.once("PREVIEW_PAGES", () -> known);
  }

  private static byte[] randomKey() {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    return key;
  }

  private static SecretKeySpec loadKey(Path file) {
    String hex = Configured.text(file, 1024);
    if (!hex.matches("[0-9a-fA-F]{64}")) throw new IllegalArgumentException();
    return new SecretKeySpec(HexFormat.of().parseHex(hex), "HmacSHA256");
  }
}
