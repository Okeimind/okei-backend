package io.github.okeimind.ops.internal.jobs;

import java.time.Clock;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Trava das tarefas recorrentes na tabela {@code shedlock}, que não tem dado de tenant. Os
 * instantes vêm do {@link Clock} injetado e são gravados em UTC.
 *
 * <p>O ShedLock lê a hora pelo {@link ClockProvider}, um relógio estático da biblioteca. {@link
 * #jdbc} aponta esse relógio para o {@link Clock} da aplicação. Por ser estático, ele vale para a
 * JVM inteira; em produção há uma aplicação por JVM.
 */
public final class SchedulerLocks {

  static final String TABLE = "public.shedlock";

  private SchedulerLocks() {}

  public static LockProvider jdbc(DataSource dataSource, Clock clock) {
    ClockProvider.setClock(clock);
    return new JdbcTemplateLockProvider(
        JdbcTemplateLockProvider.Configuration.builder()
            .withJdbcTemplate(new JdbcTemplate(dataSource))
            .withTableName(TABLE)
            .forceUtcTimeZone()
            .build());
  }
}
