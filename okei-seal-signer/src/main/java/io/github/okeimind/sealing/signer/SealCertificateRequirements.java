package io.github.okeimind.sealing.signer;

import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * O que o certificado de selo precisa cumprir, além de chegar a uma âncora da lista. Segue o perfil
 * de selo eletrônico do DOC-ICP-04 versão 8.3 (Anexo I, item 2): {@code digitalSignature} é
 * obrigatório, e {@code nonRepudiation} é só permitido, por isso não é exigido.
 */
enum SealCertificateRequirements {
  KEY("its key must be RSA, and no RSA key below the trust anchor may have less than 2048 bits"),
  SIGNATURE("no certificate below the trust anchor may be signed with SHA-1"),
  KEY_USAGE("the key usage must have digitalSignature"),
  NOT_A_CA("it must not be a certificate authority"),
  VALIDITY("every certificate and the trust anchor must be within their validity");

  private static final int DIGITAL_SIGNATURE = 0;

  private final String message;

  SealCertificateRequirements(String message) {
    this.message = message;
  }

  String message() {
    return "the seal certificate was refused: " + message;
  }

  /**
   * Primeiro requisito descumprido, se houver.
   *
   * @param path do certificado de selo até o emitido pela âncora
   * @param anchor a âncora, da qual só a validade conta
   * @param production se todos os requisitos valem; no sandbox e na integração, só os três
   *     primeiros
   */
  static Optional<SealCertificateRequirements> unmet(
      List<X509Certificate> path,
      Optional<X509Certificate> anchor,
      boolean production,
      Instant at) {
    X509Certificate seal = path.getFirst();
    if (!CertificateStrength.hasStrongRsaKey(seal)
        || !path.stream().allMatch(CertificateStrength::hasNoWeakRsaKey)) {
      return Optional.of(KEY);
    }
    if (!path.stream().allMatch(CertificateStrength::hasStrongSignature)) {
      return Optional.of(SIGNATURE);
    }
    boolean[] usage = seal.getKeyUsage();
    if (usage == null || !usage[DIGITAL_SIGNATURE]) {
      return Optional.of(KEY_USAGE);
    }
    if (!production) {
      return Optional.empty();
    }
    if (seal.getBasicConstraints() != -1) {
      return Optional.of(NOT_A_CA);
    }
    if (!Stream.concat(path.stream(), anchor.stream()).allMatch(item -> isValid(item, at))) {
      return Optional.of(VALIDITY);
    }
    return Optional.empty();
  }

  private static boolean isValid(X509Certificate certificate, Instant at) {
    try {
      certificate.checkValidity(Date.from(at));
      return true;
    } catch (CertificateException e) {
      return false;
    }
  }
}
