package io.github.okeimind.audit.anchor;

import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuração do job de checkpoint ({@code okei.audit.anchor.*}).
 *
 * @param interval intervalo entre rodadas, também a espera antes da primeira
 * @param lockAtMostFor tempo máximo da trava do ShedLock de uma rodada; precisa passar da soma dos
 *     prazos de uma rodada nos dois ambientes ({@link #requireLockCovers})
 * @param wormTimeout prazo reservado às chamadas à WORM de uma rodada de um ambiente, usado só na
 *     conta da trava; o adaptador do provedor tem prazos próprios, por chamada
 * @param conferenceInterval intervalo entre conferências diárias contra a WORM, também a espera
 *     antes da primeira
 * @param conferenceLockAtMostFor tempo máximo da trava do ShedLock de uma conferência
 */
@ConfigurationProperties(AnchorProperties.PREFIX)
public record AnchorProperties(
    @DefaultValue(AnchorProperties.DEFAULT_INTERVAL) Duration interval,
    @DefaultValue(AnchorProperties.DEFAULT_LOCK_AT_MOST_FOR) Duration lockAtMostFor,
    @DefaultValue("30s") Duration wormTimeout,
    @DefaultValue(AnchorProperties.DEFAULT_CONFERENCE_INTERVAL) Duration conferenceInterval,
    @DefaultValue(AnchorProperties.DEFAULT_CONFERENCE_LOCK_AT_MOST_FOR)
        Duration conferenceLockAtMostFor) {

  public static final String PREFIX = "okei.audit.anchor";

  /** Padrões repetidos nas anotações do {@link AnchorJob}; o teste de unidade confere os dois. */
  static final String DEFAULT_INTERVAL = "PT1M";

  static final String DEFAULT_LOCK_AT_MOST_FOR = "PT5M";

  static final String DEFAULT_CONFERENCE_INTERVAL = "P1D";

  static final String DEFAULT_CONFERENCE_LOCK_AT_MOST_FOR = "PT1H";

  public AnchorProperties {
    positive(interval, PREFIX + ".interval");
    positive(lockAtMostFor, PREFIX + ".lock-at-most-for");
    positive(wormTimeout, PREFIX + ".worm-timeout");
    positive(conferenceInterval, PREFIX + ".conference-interval");
    positive(conferenceLockAtMostFor, PREFIX + ".conference-lock-at-most-for");
  }

  /**
   * Prazo de uma rodada nos dois ambientes: em cada um, o prazo de conexão e o de leitura da TSA e
   * o prazo da WORM.
   */
  Duration roundBudget(Duration tsaConnectTimeout, Duration tsaReadTimeout) {
    return tsaConnectTimeout
        .plus(tsaReadTimeout)
        .plus(wormTimeout)
        .multipliedBy(CheckpointWorm.ENVIRONMENTS.size());
  }

  /**
   * Recusa a trava que vence antes de uma rodada lenta terminar: com ela vencida, outra instância
   * começa a mesma rodada durante a TSA lenta.
   *
   * @throws IllegalStateException se {@code lockAtMostFor} não passa de {@link #roundBudget}
   */
  void requireLockCovers(Duration tsaConnectTimeout, Duration tsaReadTimeout) {
    if (lockAtMostFor.compareTo(roundBudget(tsaConnectTimeout, tsaReadTimeout)) <= 0) {
      throw new IllegalStateException(
          PREFIX
              + ".lock-at-most-for must be longer than the TSA connect and read timeouts plus"
              + " the WORM timeout, for both environments");
    }
  }

  private static void positive(Duration value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isNegative() || value.isZero()) {
      throw new IllegalArgumentException(name + " must be positive");
    }
  }
}
