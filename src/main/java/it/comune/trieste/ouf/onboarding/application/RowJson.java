package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.function.Consumer;

/** Strict wire format for ouf.row-model.v1. Never change the native v1 hash. */
final class RowJson {
  private RowJson() {}
  static final ObjectMapper JSON = new ObjectMapper()
      .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  static final int MAX_BYTES = 2 * 1024 * 1024;

  static void require(boolean valid, String code) {
    if (!valid) throw new IllegalArgumentException(code);
  }

  /**
   * What a document with one digest and one group for each row of a file may weigh: MAX_BYTES up to 10,000 rows, then
   * 3 MiB every 10,000. An installation has the rows twice: with 100,000 it stays below the 32 MiB of the Gateway,
   * and the check, that has them once, below its 16 MiB.
   */
  static int fileBytes(long rows) {
    require(rows >= 0 && rows <= CsvLimits.ROWS, "CSV_COUNTS");
    return rows <= 10_000 ? MAX_BYTES : (int)((rows + 9_999) / 10_000) * (3 << 20);
  }

  /** What a candidate, or the command that installs it, may weigh. Only their asset grows with the file. */
  static int fileBytes(JsonNode document) { return fileBytes(document.at("/asset/rowHashes").size()); }

  static ObjectNode parse(byte[] bytes) { return parse(bytes, MAX_BYTES); }

  /** A document of this database that carries the rows of a file. Its size was checked when it was written. */
  static ObjectNode parseFile(String document) {
    return parse(document.getBytes(StandardCharsets.UTF_8), fileBytes(CsvLimits.ROWS));
  }

  private static ObjectNode parse(byte[] bytes, int limit) {
    require(bytes.length <= limit, "ROW_SIZE");
    try {
      var node = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString());
      require(node != null && node.isObject(), "JSON_OBJECT");
      write(node, part -> part.setLength(0));
      return (ObjectNode)node;
    } catch (IOException e) {
      throw new IllegalArgumentException("JSON_INVALID");
    }
  }

  static String hash(JsonNode value) {
    try {
      var sha = MessageDigest.getInstance("SHA-256");
      write(value, part -> {
        sha.update(part.toString().getBytes(StandardCharsets.UTF_8));
        part.setLength(0);
      });
      return "sha256:" + HexFormat.of().formatHex(sha.digest());
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  static String canonical(JsonNode value) {
    var out = new StringBuilder();
    append(value, out, 0, part -> {});
    return out.toString();
  }

  /** The bytes of the canonical form. */
  static long size(JsonNode value) {
    long[] bytes = {0};
    write(value, part -> {
      bytes[0] += part.toString().getBytes(StandardCharsets.UTF_8).length;
      part.setLength(0);
    });
    return bytes[0];
  }

  // The canonical form in parts, for who does not need all of it in memory. Every part has whole characters.
  private static void write(JsonNode value, Consumer<StringBuilder> sink) {
    var out = new StringBuilder();
    append(value, out, 0, sink);
    sink.accept(out);
  }

  private static void append(JsonNode value, StringBuilder out, int depth, Consumer<StringBuilder> sink) {
    require(depth <= 128, "JSON_DEPTH");
    if (out.length() >= 8192) sink.accept(out);
    if (value.isObject()) {
      out.append('{');
      var keys = new TreeSet<String>();
      value.fieldNames().forEachRemaining(keys::add); // String natural order is unsigned UTF-16
      boolean first = true;
      for (String key : keys) {
        if (!first) out.append(',');
        first = false;
        quote(key, out);
        append(value.get(key), out.append(':'), depth + 1, sink);
      }
      out.append('}');
    } else if (value.isArray()) {
      out.append('[');
      for (int i = 0; i < value.size(); i++) {
        if (i > 0) out.append(',');
        append(value.get(i), out, depth + 1, sink);
      }
      out.append(']');
    } else if (value.isTextual()) quote(value.textValue(), out);
    else if (value.isBoolean() || value.isNull()) out.append(value.asText());
    else {
      require(value.isIntegralNumber() && value.canConvertToLong()
          && value.longValue() > -(1L << 53) && value.longValue() < (1L << 53), "JSON_UNSAFE_NUMBER");
      out.append(value.longValue());
    }
  }

  private static void quote(String s, StringBuilder out) {
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"', '\\' -> out.append('\\').append(c);
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 32) out.append("\\u00").append(HexFormat.of().toHexDigits((byte)c));
          else if (Character.isSurrogate(c)) {
            require(i+1 < s.length() && Character.isSurrogatePair(c, s.charAt(i+1)), "JSON_SURROGATE");
            out.append(c).append(s.charAt(++i));
          } else out.append(c);
        }
      }
    }
    out.append('"');
  }
}
