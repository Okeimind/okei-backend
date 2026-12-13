package io.github.okeimind.privacy.internal.keys;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;

/**
 * Pool de uma conexão do keystore com o papel {@code ks_maintainer}, só para a reescrita diária.
 * Não é bean do tipo {@link DataSource}, como o {@link KeystoreDatabase}.
 */
public final class KeystoreMaintenanceDatabase implements AutoCloseable {

  private final HikariDataSource dataSource;

  KeystoreMaintenanceDatabase(HikariDataSource dataSource) {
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
    return "KeystoreMaintenanceDatabase";
  }
}
