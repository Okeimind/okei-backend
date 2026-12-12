package io.github.okeimind.privacy.internal.keys;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;

/**
 * Pool de conexões do keystore, com o papel de runtime. Não é bean do tipo {@link DataSource}: o
 * banco principal continua sendo o único {@code DataSource} do contexto, e o pool do keystore não
 * entra no health nem no Flyway do Spring Boot. As conexões abrem na primeira consulta.
 */
public final class KeystoreDatabase implements AutoCloseable {

  private final HikariDataSource dataSource;

  KeystoreDatabase(HikariDataSource dataSource) {
    this.dataSource = dataSource;
  }

  public DataSource dataSource() {
    return dataSource;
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
