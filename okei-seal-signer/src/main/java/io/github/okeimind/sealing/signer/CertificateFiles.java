package io.github.okeimind.sealing.signer;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;

/** Leitura de certificados públicos em PEM ou DER, um ou mais por arquivo. */
final class CertificateFiles {

  private CertificateFiles() {}

  /** Certificados do arquivo; lista vazia para arquivo vazio. O erro cita só a propriedade. */
  static List<X509Certificate> read(String property, Path file) {
    try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
      return CertificateFactory.getInstance("X.509").generateCertificates(in).stream()
          .map(X509Certificate.class::cast)
          .toList();
    } catch (IOException | CertificateException e) {
      throw new StartupRefusedException(property + " could not be read as certificates");
    }
  }
}
