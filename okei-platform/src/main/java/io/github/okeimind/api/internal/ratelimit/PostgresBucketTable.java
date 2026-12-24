package io.github.okeimind.api.internal.ratelimit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Predicate;
import javax.sql.DataSource;

/**
 * As linhas de {@value BucketStateRepository#TABLE} cuja chave começa pelo prefixo da classe, pela
 * chave primária. Usa o pool do limitador, com os tempos máximos dele.
 */
public final class PostgresBucketTable implements BucketTable {

  private static final int KEY_BYTES = 32;
  private static final String IN_CLASS =
      " FROM " + BucketStateRepository.TABLE + " WHERE key_hmac BETWEEN ? AND ?";

  private final DataSource dataSource;
  private final byte[] first;
  private final byte[] last;

  public PostgresBucketTable(DataSource dataSource, byte[] prefix) {
    this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    this.first = Arrays.copyOf(prefix, KEY_BYTES);
    this.last = Arrays.copyOf(prefix, KEY_BYTES);
    Arrays.fill(last, prefix.length, KEY_BYTES, (byte) 0xFF);
  }

  /** Só a consulta de uma chave de qualquer classe, sem contar nem apagar linhas. */
  public static Predicate<byte[]> lookup(DataSource dataSource) {
    return new PostgresBucketTable(dataSource, new byte[0])::contains;
  }

  @Override
  public boolean contains(byte[] key) {
    try (Connection connection = dataSource.getConnection();
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT 1 FROM " + BucketStateRepository.TABLE + " WHERE key_hmac = ?")) {
      statement.setBytes(1, key);
      try (ResultSet row = statement.executeQuery()) {
        return row.next();
      }
    } catch (SQLException error) {
      throw new IllegalStateException("rate limit bucket lookup failed", error);
    }
  }

  @Override
  public int countUpTo(int limit) {
    try (Connection connection = dataSource.getConnection();
        PreparedStatement statement =
            connection.prepareStatement(
                "SELECT count(*) FROM (SELECT 1" + IN_CLASS + " LIMIT ?) AS counted")) {
      statement.setBytes(1, first);
      statement.setBytes(2, last);
      statement.setInt(3, limit);
      try (ResultSet row = statement.executeQuery()) {
        row.next();
        return row.getInt(1);
      }
    } catch (SQLException error) {
      throw new IllegalStateException("rate limit bucket count failed", error);
    }
  }

  @Override
  public int deleteExpired(Instant now, int limit) {
    try (Connection connection = dataSource.getConnection();
        PreparedStatement statement =
            connection.prepareStatement(
                "DELETE FROM "
                    + BucketStateRepository.TABLE
                    + " WHERE key_hmac IN (SELECT key_hmac"
                    + IN_CLASS
                    + " AND expires_at < ? LIMIT ? FOR UPDATE SKIP LOCKED)")) {
      statement.setBytes(1, first);
      statement.setBytes(2, last);
      statement.setObject(3, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
      statement.setInt(4, limit);
      return statement.executeUpdate();
    } catch (SQLException error) {
      throw new IllegalStateException("rate limit bucket cleanup failed", error);
    }
  }
}
