package io.github.okeimind.webhooks;

import java.util.Map;

/**
 * Volume do estresse de {@link OutboxConcurrencyIT}: o comum, ou o da propriedade quando ela vem.
 * No CI da main o volume cheio é obrigatório, e um valor menor é recusado em vez de corrigido, para
 * o job não passar com o volume comum sem ninguém notar.
 */
final class OutboxStressVolume {

  static final String PROPERTY = "okei.outbox.stress.committed";

  /** Transações confirmadas por rodada sem a propriedade. */
  static final int COMMON = 5_000;

  /** Mínimo de transações confirmadas por rodada no CI da main. */
  static final int MAIN_CI_FLOOR = 200_000;

  private OutboxStressVolume() {}

  /**
   * Transações confirmadas por rodada.
   *
   * @param property o valor de {@link #PROPERTY}, ou nulo quando ela não foi passada
   * @param env as variáveis de ambiente do processo
   */
  static int committedPerRound(String property, Map<String, String> env) {
    int committed = property == null ? COMMON : parse(property);
    if (isMainCi(env) && committed < MAIN_CI_FLOOR) {
      throw new IllegalStateException(
          "the CI of main needs -D"
              + PROPERTY
              + "="
              + MAIN_CI_FLOOR
              + " or more, but the volume is "
              + committed
              + (property == null ? " (property not set)" : ""));
    }
    return committed;
  }

  /** Push na main, pelas variáveis que o GitHub Actions define em todo job. */
  private static boolean isMainCi(Map<String, String> env) {
    return "push".equals(env.get("GITHUB_EVENT_NAME"))
        && "refs/heads/main".equals(env.get("GITHUB_REF"));
  }

  /** Zero ou menos daria um plano vazio, que passa sem gravar nada. */
  private static int parse(String property) {
    try {
      int committed = Integer.parseInt(property);
      if (committed > 0) {
        return committed;
      }
    } catch (NumberFormatException e) {
      // Cai na recusa abaixo.
    }
    throw new IllegalStateException(PROPERTY + " must be a positive integer: '" + property + "'");
  }
}
