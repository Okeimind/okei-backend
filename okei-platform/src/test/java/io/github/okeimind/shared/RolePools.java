package io.github.okeimind.shared;

import com.zaxxer.hikari.HikariDataSource;
import java.util.Map;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.springframework.context.ApplicationContext;

/** Pools do PostgreSQL de um processo, pelo nome que a conferência da subida usa. */
final class RolePools {

  private RolePools() {}

  static Map<String, HikariDataSource> of(ApplicationContext process) {
    Map<String, HikariDataSource> pools = new TreeMap<>();
    HikariDataSource main = DatabaseRoleStartupCheck.hikariOf(process.getBean(DataSource.class));
    if (main != null) {
      pools.put("main", main);
    }
    process
        .getBeansOfType(OwnsRuntimePool.class)
        .values()
        .forEach(
            owner -> owner.runtimePool().ifPresent(pool -> pools.put(pool.name(), pool.pool())));
    return pools;
  }
}
