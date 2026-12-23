package io.github.okeimind.shared;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/**
 * Regra do modo compliance da WORM: o bucket de cada ambiente tem bloqueio de objeto ligado em modo
 * compliance com retenção padrão de pelo menos {@code okei.worm.minimum-retention}, e cada versão
 * lida está em modo compliance com retenção até pelo menos o instante da gravação mais esse prazo.
 *
 * <p>O modo simulado do adaptador local vale só no modo local ({@link
 * LocalEnvironmentGuard#isLocalMode}). Fora dele, o prazo é obrigatório.
 */
public final class WormCompliance {

  /** Prazo mínimo de retenção de cada versão, contado da gravação. */
  public static final String MINIMUM_RETENTION_PROPERTY = "okei.worm.minimum-retention";

  /** Motivos de recusa do bucket, conjunto fechado. */
  public enum BucketProblem {
    /** O bucket não tem bloqueio de objeto ligado. */
    NO_OBJECT_LOCK("no_object_lock"),
    /** O bloqueio padrão do bucket está em modo governance. */
    GOVERNANCE_MODE("governance_mode"),
    /** O bucket não tem retenção padrão, ou ela é menor que o prazo configurado. */
    SHORT_RETENTION("short_retention"),
    /** O modo simulado do adaptador local fora do modo local. */
    SIMULATED_OUTSIDE_LOCAL_MODE("simulated_outside_local_mode");

    private final String value;

    BucketProblem(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }
  }

  private final @Nullable Duration minimumRetention;
  private final boolean localMode;

  /**
   * @param minimumRetention prazo mínimo de retenção; obrigatório fora do modo local
   * @param localMode se a aplicação está no modo local
   */
  public WormCompliance(@Nullable Duration minimumRetention, boolean localMode) {
    if (minimumRetention != null && (minimumRetention.isNegative() || minimumRetention.isZero())) {
      throw new IllegalArgumentException(MINIMUM_RETENTION_PROPERTY + " must be positive");
    }
    if (minimumRetention == null && !localMode) {
      throw new IllegalStateException(
          "Refusing to start: "
              + MINIMUM_RETENTION_PROPERTY
              + " is required outside the local mode");
    }
    this.minimumRetention = minimumRetention;
    this.localMode = localMode;
  }

  /**
   * Lê o prazo de {@code okei.worm.minimum-retention} e o modo local do ambiente.
   *
   * @throws IllegalStateException fora do modo local, sem o prazo; a mensagem nomeia a propriedade
   *     e não traz valor
   */
  public static WormCompliance from(Environment environment) {
    Duration minimum =
        Binder.get(environment).bind(MINIMUM_RETENTION_PROPERTY, Duration.class).orElse(null);
    return new WormCompliance(minimum, LocalEnvironmentGuard.isLocalMode(environment));
  }

  /** O problema do bloqueio do bucket, ou vazio quando ele está em modo compliance. */
  public Optional<BucketProblem> bucketProblem(WormBucketLock lock) {
    Objects.requireNonNull(lock, "lock");
    return switch (lock.mode()) {
      case SIMULATED ->
          localMode ? Optional.empty() : Optional.of(BucketProblem.SIMULATED_OUTSIDE_LOCAL_MODE);
      case NONE -> Optional.of(BucketProblem.NO_OBJECT_LOCK);
      case GOVERNANCE -> Optional.of(BucketProblem.GOVERNANCE_MODE);
      case COMPLIANCE -> {
        Duration retention = lock.defaultRetention();
        boolean shortRetention =
            retention == null
                || minimumRetention != null && retention.compareTo(minimumRetention) < 0;
        yield shortRetention ? Optional.of(BucketProblem.SHORT_RETENTION) : Optional.empty();
      }
    };
  }

  /**
   * A versão está em modo compliance com retenção até pelo menos {@code writtenAt} mais o prazo; no
   * modo local, o modo simulado também vale. Sem retenção reportada, não está.
   */
  public boolean versionCompliant(Optional<WormRetention> retention, Instant writtenAt) {
    Objects.requireNonNull(writtenAt, "writtenAt");
    if (retention.isEmpty()) {
      return false;
    }
    WormRetention reported = retention.get();
    return switch (reported.mode()) {
      case SIMULATED -> localMode;
      case NONE, GOVERNANCE -> false;
      case COMPLIANCE -> {
        Instant until = reported.retainUntil();
        yield until != null
            && (minimumRetention == null || !until.isBefore(writtenAt.plus(minimumRetention)));
      }
    };
  }

  /**
   * A versão está em modo compliance (ou no simulado, no modo local), sem olhar a data. Em modo
   * compliance a retenção não encurta: a data conferida uma vez continua valendo.
   */
  public boolean modeCompliant(Optional<WormRetention> retention) {
    if (retention.isEmpty()) {
      return false;
    }
    return switch (retention.get().mode()) {
      case SIMULATED -> localMode;
      case COMPLIANCE -> retention.get().retainUntil() != null;
      case NONE, GOVERNANCE -> false;
    };
  }

  @Override
  public String toString() {
    return "WormCompliance[minimumRetention=" + minimumRetention + ", localMode=" + localMode + "]";
  }
}
