package io.github.okeimind.ops.jobs;

import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.PermanentJobFailureException;
import io.github.okeimind.ops.PhasedJobHandler;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tratador de teste do modo de três fases: gera um valor aleatório, grava só o HMAC dele no desafio
 * pendente, entrega o valor ao provedor e grava o resultado. Não guarda nada da execução em campo.
 */
class ChallengeHandler implements PhasedJobHandler<String, ChallengeHandler.Outcome> {

  /** Resultado de domínio da chamada. */
  enum Outcome {
    ACCEPTED,
    REFUSED
  }

  /** Provedor de teste, chamado na segunda fase. */
  interface Provider {
    Outcome send(Job job, String value) throws Exception;

    /** Roda no começo da segunda fase, antes de o tratador ler o valor. */
    default void beforeSend(Job job) throws Exception {}
  }

  /** Queda da execução: um {@link Error}, que a fila não trata, mata a thread no ponto. */
  static final class SimulatedCrash extends Error {
    private static final long serialVersionUID = 1L;

    SimulatedCrash() {
      super("simulated crash");
    }
  }

  static final class AttemptLimitException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  static final class ChallengeClosedException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  private static final SecureRandom RANDOM = new SecureRandom();

  private final String type;
  private final JdbcTemplate jdbc;
  private final byte[] hmacKey;
  private final int attemptLimit;
  private final Provider provider;

  ChallengeHandler(
      String type, DataSource worker, byte[] hmacKey, int attemptLimit, Provider provider) {
    this.type = type;
    this.jdbc = new JdbcTemplate(worker);
    this.hmacKey = hmacKey.clone();
    this.attemptLimit = attemptLimit;
    this.provider = provider;
  }

  @Override
  public String type() {
    return type;
  }

  @Override
  public EphemeralValue<String> prepare(Job job) throws Exception {
    if (job.attempt() > attemptLimit) {
      throw new PermanentJobFailureException(new AttemptLimitException());
    }
    byte[] random = new byte[16];
    RANDOM.nextBytes(random);
    String value = "canary" + HexFormat.of().formatHex(random);
    int updated =
        jdbc.update(
            "UPDATE phases_test.challenge SET hmac = ? WHERE id = ? AND status = 'pending'",
            hmac(hmacKey, value),
            challengeOf(job));
    if (updated == 0) {
      throw new PermanentJobFailureException(new ChallengeClosedException());
    }
    return EphemeralValue.of(value);
  }

  @Override
  public Outcome call(Job job, EphemeralValue<String> value) throws Exception {
    provider.beforeSend(job);
    return provider.send(job, value.get());
  }

  @Override
  public void apply(Job job, EphemeralValue<String> value, Outcome result) {
    jdbc.update(
        "UPDATE phases_test.challenge SET status = ?, recorded_by = ? WHERE id = ?",
        result == Outcome.ACCEPTED ? "accepted" : "refused",
        job.attempt(),
        challengeOf(job));
  }

  @Override
  public Duration callDeadline() {
    return Duration.ofSeconds(30);
  }

  @Override
  public Duration applyDeadline() {
    return Duration.ofSeconds(1);
  }

  static UUID challengeOf(Job job) {
    return job.payload().uuid("challengeId");
  }

  static byte[] hmac(byte[] key, String value) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(value.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
