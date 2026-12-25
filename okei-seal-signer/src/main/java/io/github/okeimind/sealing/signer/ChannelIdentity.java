package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;

/**
 * Identidade de um lado do canal: o SAN do tipo URI do certificado. O nome do titular não conta, e
 * um certificado com mais de um URI é recusado, porque teria mais de uma identidade.
 */
final class ChannelIdentity {

  /** Tipo do SAN URI na RFC 5280 ({@code uniformResourceIdentifier}). */
  private static final Integer URI = 6;

  private final String expected;

  private ChannelIdentity(String expected) {
    this.expected = expected;
  }

  /** O papel {@code seal} do ambiente, o único cliente aceito. */
  static ChannelIdentity seal(SealEnvironment environment) {
    return new ChannelIdentity("urn:okei:role:seal:" + environment.id());
  }

  /** O próprio {@code seal-signer} do ambiente. */
  static ChannelIdentity signer(SealEnvironment environment) {
    return new ChannelIdentity("urn:okei:role:seal-signer:" + environment.id());
  }

  /** O valor do SAN. */
  String uri() {
    return expected;
  }

  boolean matches(X509Certificate certificate) {
    Collection<List<?>> names;
    try {
      names = certificate.getSubjectAlternativeNames();
    } catch (CertificateParsingException e) {
      return false;
    }
    if (names == null) {
      return false;
    }
    List<?> uris =
        names.stream().filter(name -> URI.equals(name.get(0))).map(name -> name.get(1)).toList();
    return uris.equals(List.of(expected));
  }
}
