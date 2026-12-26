package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Stream;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.bouncycastle.asn1.x509.GeneralName;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Quem o servidor aceita do outro lado do canal. As identidades aceitas e recusadas estão por
 * literal. A JVM destes testes deixa oferecer TLS 1.0 e 1.1 ({@code legacy-tls.security}).
 */
class SealSignerMtlsIT {

  @TempDir static Path temp;
  private static final Map<SealEnvironment, SignerRig> RIGS = new HashMap<>();

  @BeforeAll
  static void start() {
    for (SealEnvironment environment : SealEnvironment.values()) {
      RIGS.put(environment, new SignerRig(environment, temp).start());
    }
  }

  @AfterAll
  static void stop() {
    RIGS.values().forEach(SignerRig::close);
  }

  @BeforeEach
  void reset() {
    RIGS.values()
        .forEach(rig -> {
          rig.log.objects.clear();
          rig.signings.set(0);
          rig.clock.set(SignerRig.NOW);
        });
  }

  private static byte[] send(SignerRig rig, SSLContext client, String... protocols) {
    try {
      return SignerRig.exchange(rig.port(), client, rig.message(), protocols);
    } catch (IOException e) {
      return new byte[0];
    }
  }

  private static void assertRefused(SignerRig rig, SSLContext client, String... protocols)
      throws Exception {
    LongAdder refused =
        HandshakeMetrics.counters(rig.environment).get(HandshakeRefusal.TLS_REFUSED);
    long before = refused.sum();
    assertThat(send(rig, client, protocols)).isEmpty();
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (refused.sum() == before && System.nanoTime() < end) {
      Thread.sleep(10);
    }
    assertThat(refused.sum()).isEqualTo(before + 1);
    assertThat(rig.signings).hasValue(0);
    assertThat(rig.log.objects).isEmpty();
  }

  private static void assertSigned(SignerRig rig, SSLContext client, String... protocols) {
    assertThat(SignResponseCodec.decode(send(rig, client, protocols)).result())
        .isEqualTo(SignResult.SIGNED);
    assertThat(rig.log.objects).hasSize(1);
  }

  static Stream<Arguments> refusedClients() {
    return Stream.of(SealEnvironment.values())
        .flatMap(environment -> {
          SignerRig rig = RIGS.get(environment);
          String own = environment.id();
          String other = own.equals("production") ? "sandbox" : "production";
          TestCa ca = rig.channelCa;
          TestCa otherCa =
              RIGS.get(
                      environment == SealEnvironment.PRODUCTION
                          ? SealEnvironment.SANDBOX
                          : SealEnvironment.PRODUCTION)
                  .channelCa;
          TestCa unknown = TestCa.root("AC do canal TESTE", TestCa.Marker.NONE);
          String seal = "urn:okei:role:seal:";
          return Stream.of(
              Arguments.of(environment, "sem certificado", null),
              Arguments.of(environment, "AC desconhecida", unknown.issue(leaf(seal + own))),
              Arguments.of(
                  environment, "AC do canal do outro ambiente", otherCa.issue(leaf(seal + own))),
              Arguments.of(
                  environment,
                  "vencido",
                  ca.issue(
                      leaf(seal + own).expiringAt(SignerRig.NOW.minus(Duration.ofSeconds(1))))),
              Arguments.of(environment, "worker", ca.issue(leaf("urn:okei:role:worker:" + own))),
              Arguments.of(environment, "api", ca.issue(leaf("urn:okei:role:api:" + own))),
              Arguments.of(
                  environment, "validator", ca.issue(leaf("urn:okei:role:validator:" + own))),
              Arguments.of(
                  environment,
                  "o próprio seal-signer",
                  ca.issue(leaf("urn:okei:role:seal-signer:" + own))),
              Arguments.of(environment, "seal do outro ambiente", ca.issue(leaf(seal + other))),
              Arguments.of(
                  environment,
                  "ambiente em maiúsculas",
                  ca.issue(leaf(seal + own.toUpperCase(Locale.ROOT)))),
              Arguments.of(
                  environment, "papel em maiúsculas", ca.issue(leaf("URN:OKEI:ROLE:SEAL:" + own))),
              Arguments.of(
                  environment,
                  "a identidade num SAN do tipo DNS",
                  ca.issue(leaf().withNames(new GeneralName(GeneralName.dNSName, seal + own)))),
              Arguments.of(
                  environment, "RSA de 1024 bits", ca.issue(leaf(seal + own).withKeyBits(1024))),
              Arguments.of(
                  environment,
                  "assinado com SHA-1",
                  ca.issue(leaf(seal + own).signedWith("SHA1withRSA"))),
              Arguments.of(
                  environment,
                  "intermediária assinada com SHA-1",
                  ca.intermediate("AC intermediária do canal", TestCa.Marker.NONE, "SHA1withRSA")
                      .issue(leaf(seal + own))),
              Arguments.of(environment, "seal sem ambiente", ca.issue(leaf("urn:okei:role:seal"))),
              Arguments.of(environment, "seal com sufixo", ca.issue(leaf(seal + own + ":x"))),
              Arguments.of(
                  environment,
                  "duas identidades",
                  ca.issue(leaf(seal + own, "urn:okei:role:worker:" + own))),
              Arguments.of(
                  environment, "sem SAN, com o CN seal", ca.issue(TestCa.Leaf.channel("seal"))),
              Arguments.of(
                  environment,
                  "sem SAN, com a identidade no CN",
                  ca.issue(TestCa.Leaf.channel(seal + own))));
        });
  }

  private static TestCa.Leaf leaf(String... identities) {
    return TestCa.Leaf.channel("seal", identities);
  }

  @ParameterizedTest(name = "{0}: {1}")
  @MethodSource("refusedClients")
  void clientIsRefused(SealEnvironment environment, String name, TestCa.Issued client)
      throws Exception {
    assertRefused(RIGS.get(environment), SignerRig.clientContext(client));
  }

  /** No TLS 1.2 o cliente é conferido noutro ponto do handshake; a regra é a mesma. */
  @Test
  void workerAndNoCertificateAreRefusedInTls12Too() throws Exception {
    SignerRig rig = RIGS.get(SealEnvironment.PRODUCTION);

    assertRefused(rig, SignerRig.clientContext(null), "TLSv1.2");
    assertRefused(
        rig,
        SignerRig.clientContext(rig.channelCa.issue(leaf("urn:okei:role:worker:production"))),
        "TLSv1.2");
  }

  @ParameterizedTest
  @EnumSource(SealEnvironment.class)
  void theSealOfTheEnvironmentIsAccepted(SealEnvironment environment) {
    SignerRig rig = RIGS.get(environment);

    assertSigned(rig, SignerRig.clientContext(rig.sealClient()));
  }

  /** Controle do caso da intermediária com SHA-1: com SHA-256 a mesma cadeia passa. */
  @Test
  void aSealBelowAnIntermediateIsAccepted() {
    SignerRig rig = RIGS.get(SealEnvironment.PRODUCTION);
    TestCa.Issued client =
        rig.channelCa
            .intermediate("AC intermediária do canal", TestCa.Marker.NONE)
            .issue(leaf("urn:okei:role:seal:production"));

    assertSigned(rig, SignerRig.clientContext(client));
  }

  @ParameterizedTest
  @EnumSource(SealEnvironment.class)
  void theServerShowsItsOwnIdentity(SealEnvironment environment) throws Exception {
    SignerRig rig = RIGS.get(environment);
    try (SSLSocket socket =
        SignerRig.connect(rig.port(), SignerRig.clientContext(rig.sealClient()))) {
      socket.startHandshake();
      X509Certificate server = (X509Certificate) socket.getSession().getPeerCertificates()[0];

      server.verify(rig.channelCa.certificate().getPublicKey());
      assertThat(server.getSubjectAlternativeNames())
          .containsExactly(List.of(6, "urn:okei:role:seal-signer:" + environment.id()));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"TLSv1.2", "TLSv1.3"})
  void currentTlsVersionsPass(String protocol) {
    SignerRig rig = RIGS.get(SealEnvironment.PRODUCTION);

    assertSigned(rig, SignerRig.clientContext(rig.sealClient()), protocol);
  }

  @ParameterizedTest
  @ValueSource(strings = {"TLSv1", "TLSv1.1"})
  void legacyTlsVersionsAreRefused(String protocol) throws Exception {
    // Controle: nesta JVM um servidor que aceita a versão completa o handshake com este cliente.
    assertThat(legacyHandshake(protocol)).isEqualTo(protocol);
    SignerRig rig = RIGS.get(SealEnvironment.PRODUCTION);

    assertRefused(rig, SignerRig.clientContext(rig.sealClient()), protocol);
  }

  private static String legacyHandshake(String protocol) throws Exception {
    TestCa.Issued identity =
        TestCa.root("AC de controle", TestCa.Marker.NONE).issue(leaf("urn:okei:control"));
    char[] password = TestCa.newPassword();
    KeyStore store = KeyStore.getInstance("PKCS12");
    store.load(new java.io.ByteArrayInputStream(identity.pkcs12(password)), password);
    KeyManagerFactory keys = KeyManagerFactory.getInstance("PKIX");
    keys.init(store, password);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(keys.getKeyManagers(), null, null);
    try (SSLServerSocket server =
        (SSLServerSocket)
            context
                .getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      server.setEnabledProtocols(new String[] {protocol});
      CompletableFuture<Void> accepted =
          CompletableFuture.runAsync(() -> {
            try (SSLSocket socket = (SSLSocket) server.accept()) {
              socket.startHandshake();
              socket.getOutputStream().write(1);
            } catch (IOException e) {
              throw new java.io.UncheckedIOException(e);
            }
          });
      try (SSLSocket client =
          SignerRig.connect(server.getLocalPort(), SignerRig.clientContext(null), protocol)) {
        client.startHandshake();
        accepted.get(10, TimeUnit.SECONDS);
        return client.getSession().getProtocol();
      }
    }
  }

  /**
   * O certificado é conferido em toda conexão, na hora do relógio do servidor: um cliente que já
   * passou não entra de novo por retomada de sessão depois de o certificado vencer.
   */
  @ParameterizedTest
  @ValueSource(strings = {"TLSv1.2", "TLSv1.3"})
  void aClientThatPassedIsCheckedAgainAfterItsCertificateExpires(String protocol) throws Exception {
    SignerRig rig = RIGS.get(SealEnvironment.PRODUCTION);
    TestCa.Issued shortLived =
        rig.channelCa.issue(
            leaf("urn:okei:role:seal:production")
                .expiringAt(SignerRig.NOW.plus(Duration.ofHours(1))));
    SSLContext client = SignerRig.clientContext(shortLived);
    assertSigned(rig, client, protocol);
    rig.log.objects.clear();
    rig.signings.set(0);

    rig.clock.advance(Duration.ofHours(2));

    assertRefused(rig, client, protocol);
  }
}
