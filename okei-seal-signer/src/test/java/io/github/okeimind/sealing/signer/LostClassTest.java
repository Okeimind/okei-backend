package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.sealing.protocol.SealAlgorithm;
import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignRequest;
import io.github.okeimind.sealing.protocol.SignRequestCodec;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.io.IOException;
import java.security.ProviderException;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Uma classe perdida chega ao servidor; as outras falhas continuam virando recusa. */
class LostClassTest {

  private static final OperationalLimits LIMITS =
      new OperationalLimits(5_000, 5_000, 5_000, 2, 2, 1, 1, 2);
  private static final byte[] MESSAGE =
      SignRequestCodec.encode(
          SignRequest.of(
              SealAlgorithm.RSA_PKCS1_SHA256,
              SealEnvironment.SANDBOX,
              UUID.randomUUID(),
              UUID.randomUUID(),
              new byte[32]));

  static List<Throwable> lost() {
    NoClassDefFoundError error = new NoClassDefFoundError("Could not initialize class Exemplo");
    return List.of(
        error,
        new ProviderException("falha do provedor", error),
        new IllegalStateException(new ProviderException(new ExceptionInInitializerError())));
  }

  @ParameterizedTest
  @MethodSource("lost")
  void aLostClassWhileSigningIsNotARefusal(Throwable failure) {
    assertThatThrownBy(() -> handle(null, failure)).isInstanceOf(LinkageError.class);
  }

  /** E a assinatura não sai sem o registro. */
  @ParameterizedTest
  @MethodSource("lost")
  void aLostClassWhileRecordingIsNotARefusal(Throwable failure) {
    AtomicInteger signings = new AtomicInteger();

    assertThatThrownBy(() -> handle(failure, null, signings)).isInstanceOf(LinkageError.class);
    assertThat(signings).hasValue(0);
  }

  @Test
  void otherFailuresAreStillRefusals() {
    RuntimeException common = new IllegalStateException(new ProviderException("comum"));

    assertThat(SignResponseCodec.decode(handle(common, null)).result())
        .isEqualTo(SignResult.UNAVAILABLE);
    assertThat(SignResponseCodec.decode(handle(null, common)).result())
        .isEqualTo(SignResult.UNAVAILABLE);
  }

  /** O {@code close} de um try-with-resources que falha depois de outro erro. */
  @Test
  void aSuppressedErrorIsSeen() {
    NoClassDefFoundError error = new NoClassDefFoundError("Exemplo");
    IOException first = new IOException("conexão perdida");
    first.addSuppressed(new IOException("fechamento", error));

    assertThat(LostClass.in(first)).containsSame(error);
    assertThat(LostClass.in(new IllegalStateException(first))).containsSame(error);
  }

  /** Uma exceção que é causa dela mesma, em volta, não prende a busca. */
  @Test
  void aCycleOfCausesEnds() {
    Exception first = new Exception("a");
    first.initCause(new Exception("b", first));

    assertThat(LostClass.in(first)).isEmpty();
  }

  private static byte[] handle(Throwable whileRecording, Throwable whileSigning) {
    return handle(whileRecording, whileSigning, new AtomicInteger());
  }

  private static byte[] handle(
      Throwable whileRecording, Throwable whileSigning, AtomicInteger signings) {
    try (SignatureRecorder recorder =
        new SignatureRecorder(
            (key, content) -> fail(whileRecording),
            SealEnvironment.SANDBOX,
            new CertificateId("0a1b2c", "f0".repeat(32)),
            Clock.systemUTC(),
            LIMITS)) {
      DigestSigning signing =
          (algorithm, digest) -> {
            signings.incrementAndGet();
            fail(whileSigning);
            return new byte[256];
          };
      return SignResponseCodec.encode(
          new SignRequestHandler(
                  SealEnvironment.SANDBOX,
                  recorder,
                  signing,
                  SignerEvents.silent(SealEnvironment.SANDBOX))
              .handle(MESSAGE));
    }
  }

  private static void fail(Throwable failure) {
    if (failure instanceof Error error) {
      throw error;
    }
    if (failure instanceof RuntimeException exception) {
      throw exception;
    }
  }
}
