package io.github.okeimind.privacy.internal.keys;

import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.shared.OwnsRuntimePool;
import io.github.okeimind.shared.RoleDatabase;
import io.github.okeimind.shared.RuntimePool;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Pool de conexões do keystore, com o papel de runtime. Não é bean do tipo {@link DataSource}: o
 * banco principal continua sendo o único {@code DataSource} do contexto, e o pool do keystore não
 * entra no health nem no Flyway do Spring Boot. As conexões abrem na primeira consulta.
 */
public final class KeystoreDatabase implements OwnsRuntimePool, AutoCloseable {

  private final HikariDataSource dataSource;

  KeystoreDatabase(HikariDataSource dataSource) {
    this.dataSource = dataSource;
  }

  public DataSource dataSource() {
    return dataSource;
  }

  @Override
  public Optional<RuntimePool> runtimePool() {
    return Optional.of(
        RuntimePool.of(
            "keystore", RoleDatabase.KEYSTORE, KeysAutoConfiguration.DATASOURCE, dataSource));
  }

  @Override
  public void close() {
    dataSource.close();
  }

  @Override
  public String toString() {
    return "KeystoreDatabase";
  }
}
