package it.comune.trieste.ouf.onboarding.application;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** ouf.tls-identity.v1 for TLS-authenticated client leaves and the local client key entry. */
public final class TlsIdentity {
  private TlsIdentity() {}
  private static final Pattern SERVICE=Pattern.compile(
      "spiffe://[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?/ouf/[a-z0-9][a-z0-9-]{0,62}");

  public static String of(X509Certificate leaf) throws GeneralSecurityException {
    if(leaf==null) throw new CertificateException();
    leaf.checkValidity();
    var usage=leaf.getExtendedKeyUsage();
    if(usage!=null && !usage.isEmpty() && !usage.contains("1.3.6.1.5.5.7.3.2")) throw new CertificateException();
    String service=null;
    var names=leaf.getSubjectAlternativeNames();
    if(names!=null) for(var name:names) {
      if(!Integer.valueOf(6).equals(name.get(0))) continue;
      if(!(name.get(1) instanceof String uri)) throw new CertificateException();
      if(!uri.startsWith("spiffe://")) continue;
      if(service!=null || !SERVICE.matcher(uri).matches()) throw new CertificateException();
      service=uri;
    }
    byte[] bytes=service==null?leaf.getEncoded():service.getBytes(StandardCharsets.US_ASCII);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }
}
