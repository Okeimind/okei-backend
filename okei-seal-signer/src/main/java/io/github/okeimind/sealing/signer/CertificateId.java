package io.github.okeimind.sealing.signer;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Certificado usado na assinatura, como vai para o registro.
 *
 * @param serial bytes do serial em hexadecimal minúsculo, sem o byte de sinal
 * @param sha256 SHA-256 do certificado em DER, em hexadecimal minúsculo
 */
record CertificateId(String serial, String sha256) {

  /** De 1 a 20 bytes, o limite do serial na RFC 5280. */
  static final Pattern SERIAL = Pattern.compile("(?:[0-9a-f]{2}){1,20}");

  static CertificateId of(X509Certificate certificate) throws GeneralSecurityException {
    HexFormat hex = HexFormat.of();
    byte[] serial = certificate.getSerialNumber().toByteArray();
    boolean signByte = serial.length > 1 && serial[0] == 0;
    String text = hex.formatHex(serial, signByte ? 1 : 0, serial.length);
    if (certificate.getSerialNumber().signum() < 0 || !SERIAL.matcher(text).matches()) {
      throw new GeneralSecurityException("certificate serial out of bounds");
    }
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
    return new CertificateId(text, hex.formatHex(digest));
  }
}
