package io.github.okeimind.files.internal;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.StorageEnvironment;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Leitura da tabela {@code storage_location}. A tabela não tem dado de tenant nem RLS, e a consulta
 * não precisa de contexto de tenant.
 */
public class StorageLocationRepository implements StorageLocations {

  private final JdbcTemplate jdbc;

  public StorageLocationRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  @Override
  public Optional<StorageLocation> find(StorageEnvironment environment, DataClass dataClass) {
    return jdbc
        .query(
            """
            SELECT id, provider, endpoint, region, bucket, environment, data_class
              FROM public.storage_location
             WHERE environment = ? AND data_class = ?
            """,
            StorageLocationRepository::map,
            environment.value(),
            dataClass.value())
        .stream()
        .findFirst();
  }

  private static StorageLocation map(ResultSet row, int index) throws SQLException {
    return new StorageLocation(
        row.getObject("id", UUID.class),
        row.getString("provider"),
        URI.create(row.getString("endpoint")),
        row.getString("region"),
        row.getString("bucket"),
        StorageEnvironment.fromValue(row.getString("environment")),
        DataClass.fromValue(row.getString("data_class")));
  }
}
