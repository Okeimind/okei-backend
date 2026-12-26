package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.devtools.SealCertificateCase;
import io.github.okeimind.devtools.SealCertificateCases;
import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * O que a subida exige e o que a recusa: adaptadores, limites, material do canal e configuração.
 */
class SealSignerStartupTest {

  private static final String VALUE = "valor-que-nao-pode-aparecer";

  @TempDir Path temp;
  private SignerRig rig;

  @BeforeEach
  void rig() {
    rig = new SignerRig(SealEnvironment.SANDBOX, temp);
  }

  private static TestCa.Issued sealFrom(String origin) {
    return SignerRig.seal(TestCa.Marker.of(origin));
  }

  /** Fora do modo local, com o selo e as âncoras que o ambiente aceita. */
  private SignerRig deployed() {
    SignerRig deployed = new SignerRig(SealEnvironment.SANDBOX, temp, sealFrom("okei-sandbox"));
    deployed.properties.put("okei.environment", "staging");
    deployed.properties.remove("okei.signer.profiles");
    deployed.certificates(
        "okei.signer.anchors.production-file",
        TestCa.root("Outra raiz", TestCa.Marker.NONE).certificate());
    return deployed;
  }

  private static void assertRefused(Runnable opening, String message) {
    assertThatThrownBy(opening::run)
        .isInstanceOf(StartupRefusedException.class)
        .hasMessage("Refusing to start: " + message)
        .hasNoCause();
  }

  /** Material de um processo local de verdade, com os adaptadores escolhidos por propriedade. */
  private void localAdapters() throws Exception {
    Path keys = Files.createDirectories(temp.resolve(".okei-local/signer-kms"));
    Files.write(keys.resolve("master.key"), DataKeyBytes.random());
    Files.setPosixFilePermissions(keys, PosixFilePermissions.fromString("rwx------"));
    Files.setPosixFilePermissions(
        keys.resolve("master.key"), PosixFilePermissions.fromString("rw-------"));
    var kms =
        io.github.okeimind.sealing.signer.adapters.kms.LocalPfxKeyAdapter.fromFile(
            keys.resolve("master.key"));
    rig.file(
        "okei.signer.pfx-package-file",
        "local.pkg",
        PfxPackage.build(
            SealEnvironment.SANDBOX,
            rig.material.pkcs12(),
            rig.material.password(),
            kms,
            Clock.systemUTC()));
    rig.properties.put("okei.signer.kms.adapter", "local");
    rig.properties.put("okei.signer.log.adapter", "local");
    rig.properties.put(
        "okei.signer.kms.local.master-key-file", keys.resolve("master.key").toString());
    rig.properties.put("okei.signer.log.local.directory", temp.resolve("log").toString());
  }

  private static final class DataKeyBytes {
    static byte[] random() {
      byte[] bytes = new byte[32];
      new java.security.SecureRandom().nextBytes(bytes);
      return bytes;
    }
  }

  private Runnable startFromProperties() {
    return () -> SealSigner.start(SignerProperties.of(rig.properties)).close();
  }

  // Adaptadores

  @Test
  void localAdaptersStartInTheLocalMode() throws Exception {
    localAdapters();

    assertThatCode(startFromProperties()::run).doesNotThrowAnyException();
  }

  @ParameterizedTest
  @CsvSource({
    "okei.signer.kms.adapter, okei.signer.kms.adapter is required",
    "okei.signer.log.adapter, okei.signer.log.adapter is required"
  })
  void eachMissingAdapterIsNamed(String property, String message) throws Exception {
    localAdapters();
    rig.properties.remove(property);

    assertRefused(startFromProperties(), message);
  }

  @ParameterizedTest
  @ValueSource(strings = {"okei.signer.kms.adapter", "okei.signer.log.adapter"})
  void unknownAdapterIsRefusedWithoutTheValue(String property) throws Exception {
    localAdapters();
    rig.properties.put(property, VALUE);

    assertRefused(
        startFromProperties(),
        property + " does not name an adapter that this environment accepts");
  }

  @ParameterizedTest
  @ValueSource(strings = {"integration", "staging", "production"})
  void theLocalAdaptersAreRefusedOutsideTheLocalMode(String environment) throws Exception {
    localAdapters();
    rig.properties.put("okei.environment", environment);
    rig.properties.remove("okei.signer.profiles");

    assertRefused(
        startFromProperties(),
        "okei.signer.kms.adapter does not name an adapter that this environment accepts");
    assertThatThrownBy(
            () -> SignerAdapters.log(SignerProperties.of(rig.properties), Deployment.OTHER))
        .hasMessageContaining("okei.signer.log.adapter does not name an adapter");
  }

  /** Mesmo entregues por código, os adaptadores locais não passam fora do modo local. */
  @Test
  void localAdaptersHandedInCodeAreRefusedOutsideTheLocalMode() throws Exception {
    localAdapters();
    var properties = SignerProperties.of(rig.properties);
    PfxKeyPort localKms = SignerAdapters.keys(properties, Deployment.LOCAL);
    SignatureLogPort localLog = SignerAdapters.log(properties, Deployment.LOCAL);
    SignerRig deployed = deployed();

    assertRefused(
        () -> deployed.open(localKms, deployed.log, SealKey::fromPkcs12),
        "the KMS adapter is local, outside the local mode");
    assertRefused(
        () -> deployed.open(deployed.material.kms(), localLog, SealKey::fromPkcs12),
        "the log adapter is local, outside the local mode");
    assertThatCode(() -> deployed.open().close()).doesNotThrowAnyException();
  }

  @Test
  void theLocalMasterKeyIsNotTheOneOfTheKeystore() throws Exception {
    localAdapters();
    Path other = Files.createDirectories(temp.resolve(".okei-local/kms")).resolve("master.key");
    Files.write(other, DataKeyBytes.random());
    rig.properties.put("okei.signer.kms.local.master-key-file", other.toString());

    assertRefused(
        startFromProperties(),
        "okei.signer.kms.local.master-key-file: the master key must be at"
            + " .okei-local/signer-kms/master.key");
  }

  @Test
  void aMasterKeyFileOpenToOthersIsRefused() throws Exception {
    localAdapters();
    Files.setPosixFilePermissions(
        Path.of(rig.properties.get("okei.signer.kms.local.master-key-file")),
        PosixFilePermissions.fromString("rw-r-----"));

    assertRefused(
        startFromProperties(),
        "okei.signer.kms.local.master-key-file: the master key file or its directory allows"
            + " access beyond the owner");
  }

  // Valores operacionais

  @ParameterizedTest
  @CsvSource({
    "okei.signer.read-timeout-ms, 30001, 30000",
    "okei.signer.log-timeout-ms, 30001, 30000",
    "okei.signer.max-connections, 257, 256",
    "okei.signer.handshake-timeout-ms, 5001, 5000",
    "okei.signer.max-handshakes, 257, 256",
    "okei.signer.max-handshakes-per-address, 33, 32",
    "okei.signer.max-handshakes-per-seal-address, 33, 32"
  })
  void eachOperationalValueHasACeilingOutsideTheLocalMode(
      String property, String above, String ceiling) {
    SignerRig deployed = deployed();
    // Reserva em que cabe o maior limite por endereço do seal.
    deployed.properties.put("okei.signer.max-handshakes", "64");
    deployed.properties.put("okei.signer.reserved-handshakes", "32");
    deployed.properties.put(property, above);

    assertRefused(deployed::open, property + " is above the ceiling of " + ceiling);

    deployed.properties.put(property, ceiling);
    assertThatCode(() -> deployed.open().close()).doesNotThrowAnyException();
  }

  @ParameterizedTest
  @CsvSource({
    "okei.signer.read-timeout-ms, 0",
    "okei.signer.log-timeout-ms, -1",
    "okei.signer.max-connections, muitas",
    "okei.signer.read-timeout-ms, 99999999999"
  })
  void operationalValuesArePositiveIntegersEverywhere(String property, String value) {
    rig.properties.put(property, value);

    assertRefused(rig::open, property + " must be a positive integer");
  }

  @Test
  void defaultsAreWithinTheCeilings() {
    OperationalLimits limits =
        OperationalLimits.from(SignerProperties.of(java.util.Map.of()), Deployment.OTHER);

    assertThat(limits).isEqualTo(new OperationalLimits(2_000, 5_000, 5_000, 32, 4, 8, 8, 16));
  }

  /** O primeiro handshake não depende de o sistema dar a thread dos prazos na hora. */
  @Test
  void theDeadlineThreadIsBornWithTheServer() {
    Set<Thread> before = Thread.getAllStackTraces().keySet();

    try (SealSigner signer = rig.open()) {
      assertThat(signer.port()).isPositive();
      assertThat(Thread.getAllStackTraces().keySet())
          .filteredOn(thread -> !before.contains(thread))
          .extracting(Thread::getName)
          .contains("seal-signer-deadline");
    }
  }

  // Configuração da instância

  @ParameterizedTest
  @ValueSource(
      strings = {
        "okei.signer.environment",
        "okei.signer.port",
        "okei.signer.certificate-serial",
        "okei.signer.pfx-package-file",
        "okei.signer.channel.key-store-file",
        "okei.signer.channel.key-store-password-file",
        "okei.signer.channel.ca-file"
      })
  void eachRequiredPropertyIsNamed(String property) {
    rig.properties.remove(property);

    assertRefused(rig::open, property + " is required");
  }

  @ParameterizedTest
  @CsvSource({
    "okei.signer.environment, okei.signer.environment must be production or sandbox",
    "okei.signer.port, okei.signer.port must be a port number",
    "okei.signer.bind-address, okei.signer.bind-address must be an IP address",
    "okei.signer.certificate-serial,"
        + " okei.signer.certificate-serial must be 1 to 20 bytes in lowercase hexadecimal",
    "okei.signer.pfx-package-file, okei.signer.pfx-package-file could not be read",
    "okei.signer.channel.key-store-file, okei.signer.channel.key-store-file could not be opened",
    "okei.signer.channel.ca-file,"
        + " okei.signer.channel.ca-file could not be read as certificates"
  })
  void anInvalidValueIsRefusedWithoutBeingShown(String property, String message) {
    rig.properties.put(property, VALUE);

    assertRefused(rig::open, message);
  }

  @Test
  void theSerialInTheConfigurationIsPartOfTheOpening() {
    rig.properties.put("okei.signer.certificate-serial", "0a1b2c");

    assertRefused(
        rig::open, "the PFX package was not opened for this environment and certificate serial");
  }

  @Test
  void withoutAnAddressItListensOnlyOnLoopback() {
    rig.properties.remove("okei.signer.bind-address");
    try (SealSigner signer = rig.open()) {
      assertThat(signer.address().getAddress().getHostAddress()).isEqualTo("127.0.0.1");
    }
    rig.properties.put("okei.signer.bind-address", "0.0.0.0");
    try (SealSigner signer = rig.open()) {
      assertThat(signer.address().getAddress().isAnyLocalAddress()).isTrue();
    }
  }

  // Certificado de selo

  static List<SealCertificateCase> sealCertificates() {
    return SealCertificateCases.at(SignerRig.NOW);
  }

  /** A subida confere a tabela inteira nos dois ambientes, com a âncora de cada caso na lista. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("sealCertificates")
  void onlyAnAcceptedSealCertificateStarts(SealCertificateCase item) {
    for (SealEnvironment environment : SealEnvironment.values()) {
      SignerRig started = new SignerRig(environment, temp, SignerRig.issued(item));
      boolean production = environment == SealEnvironment.PRODUCTION;
      // Fora da produção, quem recusa um certificado vencido abaixo da âncora é a cadeia.
      boolean valid = item.chain().subList(0, 2).stream().allMatch(SealSignerStartupTest::isValid);
      if (production ? item.acceptedInProduction() : item.acceptedOutsideProduction() && valid) {
        assertThatCode(() -> started.open().close())
            .as(environment.id())
            .doesNotThrowAnyException();
      } else {
        assertThatThrownBy(started::open)
            .as(environment.id())
            .isInstanceOf(StartupRefusedException.class)
            .hasNoCause();
      }
    }
  }

  private static boolean isValid(X509Certificate certificate) {
    java.util.Date now = java.util.Date.from(SignerRig.NOW);
    return !now.before(certificate.getNotBefore()) && !now.after(certificate.getNotAfter());
  }

  /** Só a instância de produção fora da integração exige que o selo não seja AC. */
  @ParameterizedTest
  @CsvSource({
    "production, PRODUCTION, none, false",
    "staging, PRODUCTION, none, false",
    "integration, PRODUCTION, okei-integration, true",
    "integration, SANDBOX, okei-integration, true",
    "production, SANDBOX, okei-sandbox, true"
  })
  void theFullProfileIsRequiredOnlyInProduction(
      String environment, SealEnvironment tenant, String origin, boolean accepted) {
    TestCa.Marker marker = origin.equals("none") ? TestCa.Marker.NONE : TestCa.Marker.of(origin);
    TestCa ca = TestCa.root("Raiz", marker);
    SignerRig deployed =
        new SignerRig(tenant, temp, ca.issue(TestCa.Leaf.seal(marker).asAuthority()));
    deployed.properties.put("okei.environment", environment);
    deployed.properties.remove("okei.signer.profiles");
    deployed.certificates(
        SignerRig.anchorsProperty(
            tenant == SealEnvironment.PRODUCTION
                ? SealEnvironment.SANDBOX
                : SealEnvironment.PRODUCTION),
        TestCa.root("Outra raiz", TestCa.Marker.NONE).certificate());

    if (accepted) {
      assertThatCode(() -> deployed.open().close()).doesNotThrowAnyException();
    } else {
      assertRefused(
          deployed::open,
          "the seal certificate was refused: it must not be a certificate authority");
    }
  }

  // Material do canal

  @ParameterizedTest
  @ValueSource(
      strings = {
        "urn:okei:role:seal-signer:production",
        "urn:okei:role:seal:sandbox",
        "urn:okei:role:seal-signer:sandbox/extra"
      })
  void theServerCertificateNeedsTheIdentityOfThisProcess(String identity) {
    char[] password = TestCa.newPassword();
    rig.file(
        "okei.signer.channel.key-store-file",
        "other-channel",
        rig.channelCa.issue(TestCa.Leaf.channel("servidor", identity)).pkcs12(password));
    rig.file(
        "okei.signer.channel.key-store-password-file",
        "other-channel-password",
        new String(password).getBytes(java.nio.charset.StandardCharsets.US_ASCII));

    assertRefused(
        rig::open,
        "okei.signer.channel.key-store-file must have one key, with the seal-signer identity of"
            + " this environment");
  }

  @Test
  void theChannelHasOneCa() {
    rig.certificates(
        "okei.signer.channel.ca-file",
        rig.channelCa.certificate(),
        TestCa.root("Outra AC", TestCa.Marker.NONE).certificate());

    assertRefused(rig::open, "okei.signer.channel.ca-file must have exactly one certificate");
  }

  /** As datas partem do relógio do sistema, que discorda do injetado nos dois casos. */
  @Test
  void theChannelCaIsWithinItsValidity() {
    Instant now = Instant.now();
    Instant from = now.minus(Duration.ofDays(1));
    Instant until = now.plus(Duration.ofDays(1));
    rig.certificates(
        "okei.signer.channel.ca-file",
        TestCa.root("AC do canal", TestCa.Marker.NONE, from, until).certificate());
    String refusal = "okei.signer.channel.ca-file has a certificate outside its validity";

    rig.clock.set(until.plusSeconds(60));
    assertRefused(rig::open, refusal);
    rig.clock.set(from.minusSeconds(60));
    assertRefused(rig::open, refusal);
    rig.clock.set(now);
    assertThatCode(() -> rig.open().close()).doesNotThrowAnyException();
  }

  @Test
  void aRefusedStartupLeavesNothingListening() throws Exception {
    int port;
    try (java.net.ServerSocket free =
        new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
      port = free.getLocalPort();
    }
    rig.properties.put("okei.signer.port", String.valueOf(port));
    rig.material.kms().fail(true);

    assertThatThrownBy(rig::open).isInstanceOf(StartupRefusedException.class);
    assertThatThrownBy(() -> new java.net.Socket("127.0.0.1", port).close())
        .isInstanceOf(java.io.IOException.class);
  }
}
