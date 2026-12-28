package it.comune.trieste.ouf.onboarding.authorization;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Read the Linux kernel discipline via the system utility, without JNI or a clock publisher. */
record KernelClockProbe(long skewMs) implements MandateClock.Probe {
  private static final int LIMIT = 4096;
  private static final int STA_UNSYNC = 0x40;
  private static final int STA_CLOCKERR = 0x1000;
  private static final Pattern FIELD = Pattern.compile(
      "(status|maxerror|return value)\\s*[:=]\\s*([0-9]+)(?:\\s+\\([^()]*\\))?");

  @Override public boolean synchronizedAt(long nowMs) {
    var command = new ProcessBuilder("/usr/sbin/adjtimex", "--print");
    command.environment().clear();
    command.environment().put("LC_ALL", "C");
    Process process = null;
    try {
      process = command.start();
      if (!process.waitFor(200, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return false;
      try (var output = process.getInputStream(); var error = process.getErrorStream()) {
        byte[] bytes = output.readNBytes(LIMIT + 1);
        return bytes.length <= LIMIT && error.read() == -1 && accepts(new String(bytes, StandardCharsets.US_ASCII));
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    } catch (IOException unavailable) {
      return false;
    } finally {
      if (process != null && process.isAlive()) process.destroyForcibly();
    }
  }

  boolean accepts(String output) {
    var fields = new java.util.HashMap<String,Long>();
    for (String line : output.lines().toList()) {
      String text = line.strip();
      if (!(text.startsWith("status:") || text.startsWith("maxerror:") || text.startsWith("return value"))) continue;
      var field = FIELD.matcher(text);
      if (!field.matches()) return false;
      try {
        if (fields.put(field.group(1), Long.parseLong(field.group(2))) != null) return false;
      } catch (NumberFormatException invalid) {
        return false;
      }
    }
    // The utility prints the return value only when it is not zero.
    return fields.containsKey("status") && fields.containsKey("maxerror")
        && fields.getOrDefault("return value", 0L) < 5
        && (fields.get("status") & (STA_UNSYNC | STA_CLOCKERR)) == 0
        && fields.get("maxerror") <= skewMs * 1000;
  }
}
