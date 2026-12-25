package io.github.okeimind.ops.internal.jobs;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuração da fila ({@code okei.jobs.*}).
 *
 * @param enabled liga o laço de execução e as tarefas recorrentes nesta instância
 * @param lease tempo que um job reivindicado fica reservado ao worker; vencido, volta à fila
 * @param batchSize jobs reivindicados por vez, por tipo
 * @param pollInterval intervalo entre duas buscas quando a fila esvazia
 * @param releaseReserve fim do prazo da parada em que os jobs do lote que não começaram voltam à
 *     fila; os que já começaram têm o prazo inteiro
 * @param backoffBase espera depois da primeira falha; dobra a cada nova falha
 * @param backoffMax teto da espera entre tentativas, de até 1 dia, o teto de atraso que a função
 *     {@code reschedule_job} aceita
 * @param backoffJitter fração da espera sorteada para baixo, de 0 a 1, para espalhar as repetições
 * @param maxAttempts tentativas de um job antes do estado final de falha
 */
@ConfigurationProperties("okei.jobs")
public record JobProperties(
    @DefaultValue("false") boolean enabled,
    @DefaultValue("5m") Duration lease,
    @DefaultValue("10") int batchSize,
    @DefaultValue("1s") Duration pollInterval,
    @DefaultValue("5s") Duration releaseReserve,
    @DefaultValue("10s") Duration backoffBase,
    @DefaultValue("1h") Duration backoffMax,
    @DefaultValue("0.2") double backoffJitter,
    @DefaultValue("8") int maxAttempts) {

  private static final Duration MAX_LEASE = Duration.ofDays(1);
  // Teto do atraso na reschedule_job do banco. Acima dele, a função recusa o reagendamento.
  private static final Duration MAX_RESCHEDULE_DELAY = Duration.ofDays(1);
  // A espera vai ao banco em milissegundos; abaixo de 1 ms ela seria zero, que a função recusa.
  private static final Duration MIN_BACKOFF = Duration.ofMillis(1);

  public JobProperties {
    requirePositive(lease, "lease");
    if (lease.compareTo(MAX_LEASE) > 0) {
      throw new IllegalArgumentException("okei.jobs.lease must be at most one day");
    }
    if (batchSize < 1 || batchSize > 1000) {
      throw new IllegalArgumentException("okei.jobs.batch-size must be between 1 and 1000");
    }
    requirePositive(pollInterval, "poll-interval");
    requirePositive(backoffBase, "backoff-base");
    if (backoffBase.compareTo(MIN_BACKOFF) < 0) {
      throw new IllegalArgumentException("okei.jobs.backoff-base must be at least 1ms");
    }
    requirePositive(backoffMax, "backoff-max");
    if (backoffMax.compareTo(MAX_RESCHEDULE_DELAY) > 0) {
      throw new IllegalArgumentException("okei.jobs.backoff-max must be at most one day");
    }
    if (backoffMax.compareTo(backoffBase) < 0) {
      throw new IllegalArgumentException("okei.jobs.backoff-max must not be below backoff-base");
    }
    if (!(backoffJitter >= 0 && backoffJitter <= 1)) {
      throw new IllegalArgumentException("okei.jobs.backoff-jitter must be between 0 and 1");
    }
    if (maxAttempts < 1) {
      throw new IllegalArgumentException("okei.jobs.max-attempts must be at least 1");
    }
  }

  private static void requirePositive(Duration value, String name) {
    if (value == null || value.isNegative() || value.isZero()) {
      throw new IllegalArgumentException("okei.jobs." + name + " must be positive");
    }
  }
}
