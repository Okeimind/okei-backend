package io.github.okeimind;

import io.github.okeimind.shared.ControlStartupRun;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

/**
 * Pisos e tetos das propriedades que espaçam ou travam os controles periódicos de segurança do
 * {@code worker}. Fora deles, um intervalo de anos ou um {@code cron} desligado pararia a âncora, a
 * conferência diária, a reescrita do keystore, o verificador de destruição ou a conferência dos
 * gatilhos do banco principal sem nenhum aviso.
 *
 * <p>Os valores vêm do {@link Environment} como texto, o mesmo que as anotações {@link Scheduled}
 * leem, e são interpretados como na ligação das propriedades: número sem unidade conta em
 * milissegundos. Propriedade ausente fica com o padrão do código, que está dentro dos limites;
 * vazia ou ilegível é recusada. Nenhum valor é corrigido.
 *
 * <p>O maior intervalo de um {@code cron} se mede da subida ao primeiro disparo e entre os disparos
 * dos próximos {@link #CRON_WINDOW}, em UTC, inclusive até o primeiro depois da janela. Dia do mês,
 * mês e dia da semana são listas independentes, então o que uma expressão pula, inclusive o dia 29
 * ou fevereiro inteiro, aparece em qualquer janela desse tamanho.
 */
final class SecurityScheduleLimits {

  /** Janela em que os disparos de um {@code cron} são percorridos. */
  static final Duration CRON_WINDOW = Duration.ofDays(366);

  /**
   * Limites de uma duração, os dois incluídos. Sem piso, vale qualquer duração positiva até o teto.
   */
  record DurationLimit(String property, @Nullable Duration floor, Duration ceiling) {}

  /** Maior intervalo aceito entre dois disparos de um {@code cron}. */
  record CronLimit(String property, Duration largestGap) {}

  static final List<DurationLimit> DURATIONS =
      List.of(
          new DurationLimit(
              "okei.audit.anchor.interval", Duration.ofSeconds(10), Duration.ofMinutes(1)),
          new DurationLimit("okei.audit.anchor.lock-at-most-for", null, Duration.ofMinutes(15)),
          new DurationLimit(
              "okei.audit.anchor.conference-interval", Duration.ofHours(1), Duration.ofDays(1)),
          new DurationLimit(
              "okei.audit.anchor.conference-lock-at-most-for", null, Duration.ofHours(2)),
          new DurationLimit("okei.audit.verify.gap-limit", null, Duration.ofMinutes(75)),
          new DurationLimit("okei.audit.verify.max-stamp-delay", null, Duration.ofMinutes(5)),
          new DurationLimit(
              "okei.keystore.rewrite.retry-interval", Duration.ofMinutes(1), Duration.ofHours(1)),
          // O servidor recebe milissegundos inteiros, e zero desliga o prazo da trava
          new DurationLimit(
              "okei.keystore.rewrite.lock-timeout", Duration.ofMillis(1), Duration.ofSeconds(5)),
          new DurationLimit(
              "okei.main-trigger-guard.interval", Duration.ofHours(1), Duration.ofDays(1)),
          new DurationLimit(
              ControlStartupRun.RETRY_INTERVAL, Duration.ofMinutes(1), Duration.ofHours(1)));

  static final List<CronLimit> CRONS =
      List.of(
          new CronLimit("okei.keystore.rewrite.cron", Duration.ofHours(1)),
          new CronLimit("okei.privacy.destruction-verifier.cron", Duration.ofDays(1)));

  private SecurityScheduleLimits() {}

  /**
   * Recusa a subida se alguma propriedade está fora do limite. A mensagem nomeia cada propriedade e
   * o limite dela, sem o valor configurado.
   *
   * @param clock pedido só quando há {@code cron} configurado
   * @throws IllegalStateException se alguma propriedade está fora do limite
   */
  static void require(Environment environment, Supplier<Clock> clock) {
    List<String> problems = new ArrayList<>();
    for (DurationLimit limit : DURATIONS) {
      String value = environment.getProperty(limit.property());
      if (value != null && !within(limit, value)) {
        problems.add(describe(limit));
      }
    }
    for (CronLimit limit : CRONS) {
      String value = environment.getProperty(limit.property());
      if (value != null && !within(limit, value, clock.get())) {
        problems.add(describe(limit));
      }
    }
    if (!problems.isEmpty()) {
      throw new IllegalStateException(
          "Refusing to start: "
              + String.join("; ", problems)
              + ". Outside the local mode, no property turns off or postpones a security control of"
              + " the worker.");
    }
  }

  private static boolean within(DurationLimit limit, String value) {
    Optional<Duration> parsed = duration(value);
    if (parsed.isEmpty()) {
      return false;
    }
    Duration duration = parsed.get();
    return duration.isPositive()
        && (limit.floor() == null || duration.compareTo(limit.floor()) >= 0)
        && duration.compareTo(limit.ceiling()) <= 0;
  }

  /** Vazio quando o texto não é duração, ou é uma que não cabe no tipo. */
  private static Optional<Duration> duration(String value) {
    try {
      return Optional.of(DurationStyle.detectAndParse(value));
    } catch (IllegalArgumentException | ArithmeticException e) {
      return Optional.empty();
    }
  }

  private static boolean within(CronLimit limit, String value, Clock clock) {
    if (value.equals(Scheduled.CRON_DISABLED) || !CronExpression.isValidExpression(value)) {
      return false;
    }
    CronExpression expression = CronExpression.parse(value);
    Duration half = limit.largestGap().dividedBy(2);
    ZonedDateTime last = clock.instant().atZone(ZoneOffset.UTC);
    ZonedDateTime end = last.plus(CRON_WINDOW);
    while (last.isBefore(end)) {
      // Um disparo na segunda metade do prazo prova que nenhum intervalo até ele passa do teto,
      // sem percorrer os do meio: o cron de segundo em segundo tem mais de 31 milhões na janela
      ZonedDateTime next = expression.next(last.plus(half));
      if (next == null || beyond(limit, last, next)) {
        next = expression.next(last);
        if (next == null || beyond(limit, last, next)) {
          return false;
        }
      }
      last = next;
    }
    return true;
  }

  private static boolean beyond(CronLimit limit, ZonedDateTime from, ZonedDateTime to) {
    return Duration.between(from, to).compareTo(limit.largestGap()) > 0;
  }

  private static String describe(DurationLimit limit) {
    return limit.property()
        + " must be "
        + (limit.floor() == null ? "positive and at most " : "between " + limit.floor() + " and ")
        + limit.ceiling()
        + " (a number without a unit counts as milliseconds)";
  }

  private static String describe(CronLimit limit) {
    return limit.property()
        + " must be a cron expression that keeps firing with at most "
        + limit.largestGap()
        + " between two runs over the next "
        + CRON_WINDOW.toDays()
        + " days, in UTC";
  }
}
