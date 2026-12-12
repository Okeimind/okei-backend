package io.github.okeimind.ops.internal.jobs;

import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Trava das tarefas recorrentes na tabela {@code shedlock}, que não tem dado de tenant. Os
 * instantes vêm do relógio da aplicação e são gravados em UTC.
 */
public final class SchedulerLocks {

  static final String TABLE = "public.shedlock";

  private SchedulerLocks() {}

  public static LockProvider jdbc(DataSource dataSource) {
    return new JdbcTemplateLockProvider(
        JdbcTemplateLockProvider.Configuration.builder()
            .withJdbcTemplate(new JdbcTemplate(dataSource))
            .withTableName(TABLE)
            .forceUtcTimeZone()
            .build());
  }
}
