package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** Strict wire format for ouf.row-model.v1. Never change the native v1 hash. */
final class RowJson {
  private RowJson() {}
  static final ObjectMapper JSON = new ObjectMapper()
      .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  static final int MAX_BYTES = 2 * 1024 * 1024;

  static void require(boolean valid, String code) {
    if (!valid) throw new IllegalArgumentException(code);
  }

  static ObjectNode parse(byte[] bytes) {
    require(bytes.length <= MAX_BYTES, "ROW_SIZE");
    try {
      var node = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString());
      require(node != null && node.isObject(), "JSON_OBJECT");
      canonical(node);
      return (ObjectNode)node;
    } catch (IOException e) {
      throw new IllegalArgumentException("JSON_INVALID");
    }
  }

  static String hash(JsonNode value) {
    try {
      return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(canonical(value).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  static String canonical(JsonNode value) {
    var out = new StringBuilder();
    append(value, out, 0);
    return out.toString();
  }

  private static void append(JsonNode value, StringBuilder out, int depth) {
    require(depth <= 128, "JSON_DEPTH");
    if (value.isObject()) {
      out.append('{');
      var keys = new TreeSet<String>();
      value.fieldNames().forEachRemaining(keys::add); // String natural order is unsigned UTF-16
      boolean first = true;
      for (String key : keys) {
        if (!first) out.append(',');
        first = false;
        quote(key, out);
        append(value.get(key), out.append(':'), depth + 1);
      }
      out.append('}');
    } else if (value.isArray()) {
      out.append('[');
      for (int i = 0; i < value.size(); i++) {
        if (i > 0) out.append(',');
        append(value.get(i), out, depth + 1);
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
