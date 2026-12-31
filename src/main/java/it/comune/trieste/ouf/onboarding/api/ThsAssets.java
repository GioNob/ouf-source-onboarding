package it.comune.trieste.ouf.onboarding.api;

import java.io.IOException;
import java.util.Set;
import org.springframework.core.io.ClassPathResource;

/**
 * THS static assets. Each page script carries the shared session code: the Gateway routes
 * only page-owned paths, so a shared session.js under another surface is not reachable.
 */
final class ThsAssets {
  static final Set<String> PAGE_SCRIPTS = Set.of("source-api-credential.js","workflow-review.js","r2f.js", "permissions.js",
      "managed-file-picker.js", "profile-recovery.js", "resolution.js", "ingestion-run-recovery.js", "table-review.js",
      "published-data.js", "codelist-doubts.js", "file-expiry.js", "certificate-settings.js", "recoveries.js", "reference-doubts.js","references-page.js");

  static byte[] read(String name) throws IOException {
    return read(name,false);
  }

  static byte[] read(String name,boolean csvVersion) throws IOException {
    return read(name,csvVersion,false);
  }

  static byte[] read(String name,boolean csvVersion,boolean references) throws IOException {
    return read(name,csvVersion,references,false);
  }

  static byte[] read(String name,boolean csvVersion,boolean references,boolean discovery) throws IOException {
    byte[] body = new ClassPathResource("ths/" + name).getContentAsByteArray();
    if(discovery && "workflow-review.css".equals(name)) {
      byte[] rules=read("discovery-offers.css");
      var css=java.util.Arrays.copyOf(body,body.length+1+rules.length);
      css[body.length]=10;
      System.arraycopy(rules,0,css,body.length+1,rules.length);
      return css;
    }
    if("workflow-review.js".equals(name) && !csvVersion) {
      var charset=java.nio.charset.StandardCharsets.UTF_8;
      body=new String(body,charset).replaceAll("(?ms)^  // BEGIN CSV VERSION.*?^  // END CSV VERSION\\r?\\n","")
          .getBytes(charset);
    }
    if("workflow-review.js".equals(name)) {
      if(discovery) body=join(read("discovery-offers.js"),body);
      else {
        var utf8=java.nio.charset.StandardCharsets.UTF_8;
        body=new String(body,utf8).replaceAll("(?m)^ +/[*] discovery [*]/[^\\r\\n]*\\r?\\n","").getBytes(utf8);
      }
      if(references) body=join(read("references.js"),body);
      else {
        var utf8=java.nio.charset.StandardCharsets.UTF_8;
        body=new String(body,utf8).replaceAll("(?m)^    /[*] references [*]/[^\\r\\n]*\\r?\\n","").getBytes(utf8);
      }
    }
    if ("references-page.js".equals(name)) body=join(read("references.js"),body);
    if (PAGE_SCRIPTS.contains(name)) return join(read("session.js"),body);
    if ("session.js".equals(name))
      return join(new ClassPathResource("ths/transport.js").getContentAsByteArray(),body);
    return body;
  }

  static byte[] openData(String extension,boolean objectUrl) throws IOException {
    var body=read("open-data."+extension);
    if(objectUrl || !"js".equals(extension)) return body;
    var charset=java.nio.charset.StandardCharsets.UTF_8;
    return new String(body,charset).replaceAll("(?ms)^  // BEGIN OBJECT URL.*?^  // END OBJECT URL\\r?\\n","")
        .getBytes(charset);
  }

  private static byte[] join(byte[] session,byte[] body) {
    byte[] separator = {10, ';', 10}; // newline, statement terminator, newline
    byte[] out = new byte[session.length + separator.length + body.length];
    System.arraycopy(session, 0, out, 0, session.length);
    System.arraycopy(separator, 0, out, session.length, separator.length);
    System.arraycopy(body, 0, out, session.length + separator.length, body.length);
    return out;
  }

  private ThsAssets() {}
}
