package io.github.okeimind.spikes.s1.signer;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.enumerations.SignatureAlgorithm;
import eu.europa.esig.dss.model.Digest;
import eu.europa.esig.dss.token.DSSPrivateKeyEntry;
import eu.europa.esig.dss.token.Pkcs12SignatureToken;
import io.github.okeimind.devtools.CrlPublisher;
import io.github.okeimind.devtools.PkiOptions;
import io.github.okeimind.devtools.PkiStore;
import io.github.okeimind.devtools.TestPkiGenerator;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** O assinante recebe só um digest de 32 bytes e não depende de PDFBox nem de DSS. */
class DigestSignerTest {

  private static final String SIGNER_PACKAGE = "io.github.okeimind.spikes.s1.signer";

  @TempDir static Path temp;

  private static Path pkiDir;
  private static char[] password;
  private static DigestSigner signer;

  @BeforeAll
  static void openSealPkcs12() throws Exception {
    Clock clock = Clock.fixed(Instant.parse("2026-01-05T12:00:00Z"), ZoneOffset.UTC);
    var pki = TestPkiGenerator.generate(new PkiOptions(clock, URI.create("http://127.0.0.1:1")));
    pkiDir = temp.resolve("pki");
    PkiStore.write(pki, new CrlPublisher(pki, clock), pkiDir);
    password =
        Files.readString(pkiDir.resolve(PkiStore.PASSWORD_FILE), StandardCharsets.UTF_8)
            .strip()
            .toCharArray();
    try (var in = Files.newInputStream(pkiDir.resolve(PkiStore.SEAL_PKCS12))) {
      signer = DigestSigner.fromPkcs12(in, password, PkiStore.SEAL_ALIAS);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 31, 33, 64})
  void rejectsDigestsThatAreNot32BytesLong(int length) {
    assertThatThrownBy(() -> signer.sign(new byte[length], SignatureAlgorithmId.RSA_PKCS1_SHA256))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Digest must have 32 bytes, got " + length);
  }

  @Test
  void signsA32ByteDigest() {
    assertThat(signer.sign(new byte[32], SignatureAlgorithmId.RSA_PKCS1_SHA256))
        .hasSize(TestPkiGenerator.RSA_KEY_SIZE / 8);
  }

  @Test
  void signatureOfTheDigestEqualsSha256WithRsaOverTheData() throws Exception {
    byte[] data = "dados a assinar (teste)".getBytes(StandardCharsets.UTF_8);
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);

    byte[] signature = signer.sign(digest, SignatureAlgorithmId.RSA_PKCS1_SHA256);

    Signature verifier = Signature.getInstance("SHA256withRSA");
    verifier.initVerify(signer.certificateChain().getFirst());
    verifier.update(data);
    assertThat(verifier.verify(signature)).isTrue();
  }

  @Test
  void signatureEqualsTheSignDigestOfTheDssToken() throws Exception {
    byte[] digest =
        MessageDigest.getInstance("SHA-256")
            .digest("outro conteúdo (teste)".getBytes(StandardCharsets.UTF_8));

    try (Pkcs12SignatureToken token =
        new Pkcs12SignatureToken(
            pkiDir.resolve(PkiStore.SEAL_PKCS12).toFile(),
            new KeyStore.PasswordProtection(password))) {
      DSSPrivateKeyEntry key = token.getKeys().getFirst();
      byte[] fromDss =
          token
              .signDigest(
                  new Digest(DigestAlgorithm.SHA256, digest), SignatureAlgorithm.RSA_SHA256, key)
              .getValue();

      assertThat(signer.sign(digest, SignatureAlgorithmId.RSA_PKCS1_SHA256)).isEqualTo(fromDss);
    }
  }

  @Test
  void certificateChainGoesFromTheSealToTheRoot() {
    assertThat(signer.certificateChain()).hasSize(3);
    assertThat(signer.certificateChain().getFirst().getSubjectX500Principal().getName())
        .contains("Selo TESTE");
  }

  @Test
  void signerClassesDependOnlyOnTheJdk() {
    JavaClasses signerClasses =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(SIGNER_PACKAGE);

    jdkOnly(SIGNER_PACKAGE).check(signerClasses);
  }

  @Test
  void isolationRuleRejectsASignerThatOpensPdf() {
    JavaClasses leaky = new ClassFileImporter().importPackages("archfixtures.leakysigner");

    assertThat(jdkOnly("archfixtures.leakysigner").evaluate(leaky).hasViolation()).isTrue();
  }

  /** As classes do pacote só usam o JDK, as anotações JSpecify e o próprio pacote. */
  private static ArchRule jdkOnly(String packageName) {
    return classes()
        .that()
        .resideInAPackage(packageName + "..")
        .should()
        .onlyDependOnClassesThat()
        .resideInAnyPackage("java..", "org.jspecify..", packageName + "..");
  }
}
