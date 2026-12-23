package io.github.okeimind.audit.anchor;

import io.github.okeimind.devtools.PkiOptions;
import io.github.okeimind.devtools.TestPki;
import io.github.okeimind.devtools.TestPkiGenerator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

/**
 * AC de teste da âncora, gerada uma vez por JVM pelo {@code okei-devtools}: uma para cada ambiente
 * e uma de fora, a do atacante. Só certificados públicos vão para arquivo, num diretório
 * temporário.
 */
final class AnchorTestPki {

  /** Início da validade dos certificados; os relógios dos testes ficam depois dele. */
  static final Instant START = Instant.parse("2026-12-01T00:00:00Z");

  private static volatile AnchorTestPki instance;

  final TestPki production;
  final TestPki sandbox;
  final TestPki foreign;
  private final Path directory;

  private AnchorTestPki() {
    PkiOptions options =
        new PkiOptions(Clock.fixed(START, ZoneOffset.UTC), URI.create("http://localhost:9"));
    production = TestPkiGenerator.generate(options);
    sandbox = TestPkiGenerator.generate(options);
    foreign = TestPkiGenerator.generate(options);
    try {
      directory = Files.createTempDirectory("okei-anchor-anchors");
      directory.toFile().deleteOnExit();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static AnchorTestPki get() {
    AnchorTestPki current = instance;
    if (current == null) {
      synchronized (AnchorTestPki.class) {
        current = instance;
        if (current == null) {
          current = new AnchorTestPki();
          instance = current;
        }
      }
    }
    return current;
  }

  /** Endereço {@code file:} do PEM da raiz, para {@code trust-anchors}. */
  String anchorOf(TestPki pki) {
    try {
      Path file = Files.createTempFile(directory, "root", ".pem");
      file.toFile().deleteOnExit();
      Files.writeString(file, pem(pki.root().certificate()));
      return "file:" + file.toAbsolutePath();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static String pem(X509Certificate certificate) {
    try {
      String body =
          Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
              .encodeToString(certificate.getEncoded());
      return "-----BEGIN CERTIFICATE-----\n" + body + "\n-----END CERTIFICATE-----\n";
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
