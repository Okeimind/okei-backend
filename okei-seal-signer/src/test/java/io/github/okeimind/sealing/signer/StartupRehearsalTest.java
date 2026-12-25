package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** O ensaio passa pelo caminho inteiro sem tocar no que é da instância. */
class StartupRehearsalTest {

  private static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");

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
      assertThatThrownBy(() -> StartupRehearsal.run(key -> signing))
          .isInstanceOf(StartupRefusedException.class)
          .hasMessage("Refusing to start: the channel did not pass its own start-up rehearsal")
          .hasNoCause();
    }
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
