package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketImpl;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** O ensaio passa pelo caminho inteiro sem tocar no que é da instância. */
class StartupRehearsalTest {

  private static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");

  /** Duas assinaturas, um pedido malformado e, por último, o cliente sem certificado. */
  private static final int REHEARSAL_CONNECTIONS = 4;

  /** A extensão do ServerHello que escolhe o TLS 1.3; no TLS 1.2 ela não existe. */
  private static final byte[] TLS13_CHOSEN = {0, 0x2b, 0, 2, 3, 4};

  /** As classes do TLS 1.2 e as do TLS 1.3 não são as mesmas. */
  @Test
  void theRehearsalUsesBothVersionsOfTheProtocol() {
    List<ByteArrayOutputStream> answers = new CopyOnWriteArrayList<>();
    SealSignerServer.Connector real = SealSignerServer.Connector.standard();

    StartupRehearsal.run(
        DigestSigner::new,
        new SealSignerServer.Connector(
            real.threads(), real.source(), new TestListeners(() -> recording(answers))));

    // O laço cria o socket antes de aceitar, então sobra um sem uso.
    assertThat(answers.stream().filter(answer -> answer.size() > 0))
        .extracting(answer ->
            PfxPackageTest.indexOf(answer.toByteArray(), TLS13_CHOSEN) >= 0 ? "TLSv1.3" : "TLSv1.2")
        .containsExactly("TLSv1.3", "TLSv1.2", "TLSv1.3", "TLSv1.3");
  }

  private static Socket recording(List<ByteArrayOutputStream> answers) {
    ByteArrayOutputStream answer = new ByteArrayOutputStream();
    answers.add(answer);
    try {
      return new Socket((SocketImpl) null) {
        @Override
        public OutputStream getOutputStream() throws IOException {
          return new FilterOutputStream(super.getOutputStream()) {
            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
              answer.write(bytes, offset, length);
              out.write(bytes, offset, length);
            }
          };
        }
      };
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Um servidor que atende quem deveria ser recusado reprova o ensaio. */
  @Test
  void anAnswerWhereARefusalIsExpectedFailsTheRehearsal(@TempDir Path temp) {
    try (SignerRig rig = new SignerRig(SealEnvironment.SANDBOX, temp).start()) {
      InetSocketAddress server =
          new InetSocketAddress(InetAddress.getLoopbackAddress(), rig.port());

      assertThatThrownBy(() ->
              StartupRehearsal.requireRefused(server, SignerRig.clientContext(rig.sealClient())))
          .isInstanceOf(IllegalStateException.class);
      assertThatCode(() -> StartupRehearsal.requireRefused(server, SignerRig.clientContext(null)))
          .doesNotThrowAnyException();
    }
  }

  @Test
  void theRehearsalLeavesNoLineAndNoCount() {
    Map<HandshakeRefusal, LongAdder> counters = HandshakeMetrics.counters(SealEnvironment.SANDBOX);
    long before = counters.values().stream().mapToLong(LongAdder::sum).sum();
    try (LogCapture capture = new LogCapture()) {
      assertThatCode(StartupRehearsal::run).doesNotThrowAnyException();

      assertThat(capture.lines).isEmpty();
    }
    assertThat(counters.values().stream().mapToLong(LongAdder::sum).sum()).isEqualTo(before);
  }

  /** O ensaio não é só formal: sem assinatura, ou com o servidor quebrado, a subida é recusada. */
  @Test
  void aRehearsalThatIsNotSignedRefusesTheStart() {
    List<DigestSigning> broken =
        List.of(
            (algorithm, digest) -> {
              throw new IllegalStateException("nao-aparece");
            },
            (algorithm, digest) -> {
              throw new NoClassDefFoundError("nao-aparece");
            });
    for (DigestSigning signing : broken) {
      assertThatThrownBy(
              () -> StartupRehearsal.run(key -> signing, SealSignerServer.Connector.standard()))
          .isInstanceOf(StartupRefusedException.class)
          .hasMessage("Refusing to start: the channel did not pass its own start-up rehearsal")
          .hasNoCause();
    }
  }

  /**
   * A classe se perde na conexão do cliente sem certificado, a última do ensaio. Para o cliente ela
   * é uma recusa como a esperada; só o servidor sabe da falha.
   */
  @Test
  void aClassLostWhileRefusingAlsoRefusesTheStart() {
    AtomicInteger connections = new AtomicInteger();
    SealSignerServer.Connector real = SealSignerServer.Connector.standard();
    SealSignerServer.Connector losing =
        new SealSignerServer.Connector(
            real.threads(),
            socket -> {
              if (connections.incrementAndGet() == REHEARSAL_CONNECTIONS) {
                throw new NoClassDefFoundError("nao-aparece");
              }
              return real.source().apply(socket);
            },
            real.listeners());

    assertThatThrownBy(() -> StartupRehearsal.run(DigestSigner::new, losing))
        .isInstanceOf(StartupRefusedException.class)
        .hasMessage("Refusing to start: the channel did not pass its own start-up rehearsal");
    assertThat(connections).hasValue(REHEARSAL_CONNECTIONS);
  }

  /** Nada é assinado com a chave de selo antes do primeiro pedido, nem entra no registro. */
  @Test
  void theSealKeyAndTheLogOfTheInstanceAreNotUsed(@TempDir Path temp) {
    try (SignerRig rig = new SignerRig(SealEnvironment.PRODUCTION, temp).start()) {
      assertThat(rig.port()).isPositive();
      assertThat(rig.signings).hasValue(0);
      assertThat(rig.log.objects).isEmpty();
    }
  }

  @Test
  void theDisposableCertificatesAreWhatTheChannelAccepts() throws Exception {
    DisposableCertificates certificates = new DisposableCertificates(NOW);
    ChannelIdentity seal = ChannelIdentity.seal(SealEnvironment.SANDBOX);
    char[] password = TestCa.newPassword();
    KeyStore store = certificates.identity(seal, password);
    X509Certificate certificate = (X509Certificate) store.getCertificate("disposable");

    certificate.verify(certificates.ca().getPublicKey());
    certificates.ca().verify(certificates.ca().getPublicKey());
    assertThat(certificates.ca().getBasicConstraints()).isEqualTo(Integer.MAX_VALUE);
    assertThat(certificate.getBasicConstraints()).isEqualTo(-1);
    assertThat(certificate.getSubjectAlternativeNames())
        .containsExactly(List.of(6, "urn:okei:role:seal:sandbox"));
    assertThat(CertificateStrength.hasStrongRsaKey(certificate)).isTrue();
    assertThat(CertificateStrength.hasStrongSignature(certificate)).isTrue();
    assertThat(certificate.getNotBefore()).isEqualTo(Date.from(NOW.minus(Duration.ofDays(1))));
    assertThat(certificate.getNotAfter()).isEqualTo(Date.from(NOW.plus(Duration.ofDays(1))));
    // Cada ensaio tem a sua chave.
    assertThat(new DisposableCertificates(NOW).ca().getPublicKey())
        .isNotEqualTo(certificates.ca().getPublicKey());
  }
}
