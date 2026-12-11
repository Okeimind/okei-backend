package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Gravação e leitura do material da AC de teste. */
class PkiStoreTest {

  private static final Instant NOW = Instant.parse("2026-12-11T13:15:30Z");

  private static TestPki pki;
  private static MutableClock clock;

  @TempDir Path parent;

  @BeforeAll
  static void generate() {
    clock = new MutableClock(NOW);
    pki = TestPkiGenerator.generate(new PkiOptions(clock, URI.create("http://localhost:18319")));
  }

  private Path write() throws IOException {
    Path dir = parent.resolve("pki");
    PkiStore.write(pki, new CrlPublisher(pki, clock), dir);
    return dir;
  }

  @Test
  void readGivesBackTheWrittenCertificatesAndKeys() throws Exception {
    TestPki read = PkiStore.read(write());

    assertThat(read.allCertificates()).isEqualTo(pki.allCertificates());
    assertThat(read.seal().privateKey()).isEqualTo(pki.seal().privateKey());
    assertThat(read.revokedSeal().privateKey()).isEqualTo(pki.revokedSeal().privateKey());
    assertThat(read.tsa().privateKey()).isEqualTo(pki.tsa().privateKey());
    assertThat(read.intermediate().privateKey()).isEqualTo(pki.intermediate().privateKey());
    assertThat(read.root().privateKey()).isEqualTo(pki.root().privateKey());
    assertThat(read.crlBaseUri()).isEqualTo(pki.crlBaseUri());
  }

  @Test
  void writesOnlyInsideTheGivenDirectory() throws Exception {
    Path dir = write();

    try (Stream<Path> children = Files.list(parent)) {
      assertThat(children.toList()).containsExactly(dir);
    }
    try (Stream<Path> files = Files.list(dir)) {
      assertThat(files.map(file -> file.getFileName().toString()).toList())
          .containsExactlyInAnyOrder(
              "ca.p12",
              "intermediate.crl",
              "intermediate.crt",
              "pki.properties",
              "pkcs12-password.txt",
              "root.crl",
              "root.crt",
              "seal-revoked.crt",
              "seal-revoked.p12",
              "seal.crt",
              "seal.p12",
              "tsa.crt",
              "tsa.p12");
    }
  }

  @Test
  void sealKeyStoreOpensWithTheGeneratedPasswordAndCarriesTheFullChain() throws Exception {
    Path dir = write();
    char[] password =
        Files.readString(dir.resolve(PkiStore.PASSWORD_FILE), StandardCharsets.UTF_8)
            .strip()
            .toCharArray();
    KeyStore keyStore = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(dir.resolve(PkiStore.SEAL_PKCS12))) {
      keyStore.load(in, password);
    }

    assertThat(password).hasSizeGreaterThanOrEqualTo(32);
    assertThat(keyStore.getCertificateChain(PkiStore.SEAL_ALIAS))
        .containsExactlyElementsOf(pki.chainOf(pki.seal()));
  }

  @Test
  void eachWriteGeneratesANewPassword() throws Exception {
    Path first = parent.resolve("first");
    Path second = parent.resolve("second");
    PkiStore.write(pki, new CrlPublisher(pki, clock), first);
    PkiStore.write(pki, new CrlPublisher(pki, clock), second);

    assertThat(Files.readString(first.resolve(PkiStore.PASSWORD_FILE)))
        .isNotEqualTo(Files.readString(second.resolve(PkiStore.PASSWORD_FILE)));
  }

  @Test
  void privateMaterialIsReadableOnlyByTheOwner() throws Exception {
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    Path dir = write();

    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)))
        .isEqualTo("rwx------");
    for (String name :
        List.of(
            PkiStore.CA_PKCS12,
            PkiStore.SEAL_PKCS12,
            PkiStore.REVOKED_SEAL_PKCS12,
            PkiStore.TSA_PKCS12,
            PkiStore.PASSWORD_FILE)) {
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(name))))
          .as(name)
          .isEqualTo("rw-------");
    }
  }

  @Test
  void readFailsWhenTheMaterialIsMissing() {
    assertThat(PkiStore.exists(parent)).isFalse();
    assertThatThrownBy(() -> PkiStore.read(parent)).isInstanceOf(IOException.class);
  }
}
