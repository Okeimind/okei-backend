package io.github.okeimind.privacy.internal.keys;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.support.CronExpression;

/**
 * Maior intervalo entre dois disparos de um {@code cron}, em UTC, percorrendo os do próximo ano. O
 * resultado fica entre {@link #SHORTEST} e o teto de quem chama, que também vale para a expressão
 * que não dispara mais, desligada ou ilegível, aceita só no modo local.
 */
final class LargestCronGap {

  /** O {@code cron} que dispara mais de uma vez por minuto conta como de minuto em minuto. */
  static final Duration SHORTEST = Duration.ofMinutes(1);

  private static final Duration WINDOW = Duration.ofDays(366);

  private LargestCronGap() {}

  static Duration of(String cron, Instant from, Duration ceiling) {
    if (!CronExpression.isValidExpression(cron)) {
      return ceiling;
    }
    CronExpression expression = CronExpression.parse(cron);
    Duration largest = SHORTEST;
    ZonedDateTime last = expression.next(from.atZone(ZoneOffset.UTC));
    if (last == null) {
      return ceiling;
    }
    ZonedDateTime end = last.plus(WINDOW);
    while (last.isBefore(end)) {
      // Um disparo até o maior intervalo já visto prova que nenhum intervalo até ele o supera
      ZonedDateTime next = expression.next(last.plus(largest.dividedBy(2)));
      if (next == null || beyond(largest, last, next)) {
        next = expression.next(last);
        if (next == null || beyond(ceiling, last, next)) {
          return ceiling;
        }
        if (beyond(largest, last, next)) {
          largest = Duration.between(last, next);
        }
      }
      last = next;
    }
    return largest;
  }

  private static boolean beyond(Duration limit, ZonedDateTime from, @Nullable ZonedDateTime to) {
    return to == null || Duration.between(from, to).compareTo(limit) > 0;
  }
}
