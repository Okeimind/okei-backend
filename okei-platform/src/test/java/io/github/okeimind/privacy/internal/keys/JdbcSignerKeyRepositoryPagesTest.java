package io.github.okeimind.privacy.internal.keys;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeystoreAccessException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.datasource.AbstractDataSource;

/**
 * As duas leituras em massa do keystore, sobre uma tabela de mentira que obedece ao cursor e ao
 * limite da consulta: nenhuma consulta pede mais de 10.000 chaves, e todas as chaves vêm.
 */
class JdbcSignerKeyRepositoryPagesTest {

  /** Chaves pedidas ou devolvidas em cada consulta, na ordem. */
  private final List<Integer> pages = new ArrayList<>();

  /** SQLSTATE com que falha a consulta de cada número, contado do zero. */
  private final Map<Integer, String> failures = new HashMap<>();

  private List<UUID> table = List.of();

  private final JdbcSignerKeyRepository repository = new JdbcSignerKeyRepository(new Table());

  @ParameterizedTest
  @CsvSource({
    "0, 0",
    "1, 1",
    "9999, 9999",
    "10000, 10000|0",
    "10001, 10000|1",
    "20000, 10000|10000|0",
    "25000, 10000|10000|5000"
  })
  void tombstoneLogReadsEveryPage(int rows, String expected) {
    table = keys(rows);

    assertThat(repository.tombstoneLog().keySet()).containsExactlyElementsOf(table);
    assertThat(pages).isEqualTo(sizes(expected));
  }

  @ParameterizedTest
  @CsvSource({"1, 1", "10000, 10000", "10001, 10000|1", "25000, 10000|10000|5000"})
  void presentKeysAsksForAPageAtATime(int rows, String expected) {
    table = keys(rows);

    assertThat(repository.presentKeys(table).keySet()).containsExactlyElementsOf(table);
    assertThat(pages).isEqualTo(sizes(expected));
  }

  /** A página que encontra a trava ocupada é repetida, sem refazer as anteriores. */
  @Test
  void pageWithTheLockTakenIsReadAgain() {
    table = keys(25_000);
    failures.put(1, "55P03");
    failures.put(2, "55P03");

    assertThat(repository.presentKeys(table).keySet()).containsExactlyElementsOf(table);
    assertThat(pages).containsExactly(10_000, 10_000, 10_000, 10_000, 5_000);

    pages.clear();
    failures.put(1, "55P03");
    assertThat(repository.tombstoneLog().keySet()).containsExactlyElementsOf(table);
    assertThat(pages).containsExactly(10_000, 10_000, 10_000, 5_000);
  }

  @Test
  void lockThatNeverComesEndsTheRead() {
    table = keys(1);
    IntStream.range(0, 100).forEach(query -> failures.put(query, "55P03"));

    assertThatExceptionOfType(KeystoreAccessException.class)
        .isThrownBy(() -> repository.presentKeys(table))
        .extracting(KeystoreAccessException::sqlState)
        .isEqualTo("55P03");
    assertThat(pages).hasSize(30);
  }

  @Test
  void otherFailureIsNotRepeated() {
    table = keys(1);
    failures.put(0, "57014");

    assertThatExceptionOfType(KeystoreAccessException.class).isThrownBy(repository::tombstoneLog);
    assertThat(pages).hasSize(1);
  }

  private static List<Integer> sizes(String pages) {
    return Arrays.stream(pages.split("\\|")).map(Integer::valueOf).toList();
  }

  private static List<UUID> keys(int rows) {
    return LongStream.range(0, rows).mapToObj(n -> new UUID(0, n)).toList();
  }

  private final class Table extends AbstractDataSource {
    @Override
    public Connection getConnection() {
      return proxy(
          Connection.class,
          (proxy, method, args) ->
              switch (method.getName()) {
                case "prepareStatement" -> statement((String) args[0]);
                case "createArrayOf" -> proxy(Array.class, (array, get, none) -> args[1]);
                default -> neutral(method.getReturnType());
              });
    }

    @Override
    public Connection getConnection(String username, String password) {
      return getConnection();
    }

    private PreparedStatement statement(String sql) {
      Map<Integer, Object> parameters = new HashMap<>();
      return proxy(
          PreparedStatement.class,
          (proxy, method, args) -> {
            if (method.getName().startsWith("set") && args.length > 1) {
              parameters.put((Integer) args[0], args[1]);
              return null;
            }
            return method.getName().equals("executeQuery")
                ? rows(select(sql, parameters))
                : neutral(method.getReturnType());
          });
    }

    private List<UUID> select(String sql, Map<Integer, Object> parameters) throws Exception {
      List<UUID> selected;
      if (sql.contains("ANY (?)")) {
        selected = Arrays.asList((UUID[]) ((Array) parameters.get(1)).getArray());
      } else {
        assertThat(sql).contains("ORDER BY key_ref LIMIT ?");
        boolean after = sql.contains("key_ref > ?");
        int limit = (Integer) parameters.get(after ? 2 : 1);
        int from = after ? table.indexOf((UUID) parameters.get(1)) + 1 : 0;
        selected = table.subList(from, Math.min(from + limit, table.size()));
      }
      String failure = failures.remove(pages.size());
      pages.add(selected.size());
      if (failure != null) {
        throw new SQLException("failed", failure);
      }
      return selected;
    }
  }

  private static ResultSet rows(List<UUID> keys) {
    int[] current = {-1};
    return proxy(
        ResultSet.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "next" -> ++current[0] < keys.size();
              case "getObject" -> keys.get(current[0]);
              case "getTimestamp" -> Timestamp.from(Instant.EPOCH);
              case "getString" ->
                  (Integer) args[0] == 3 ? reason() : KeyEnvironment.values()[0].value();
              default -> neutral(method.getReturnType());
            });
  }

  private static String reason() {
    return DestructionReason.values()[0].value();
  }

  private static Object neutral(Class<?> type) {
    if (type == boolean.class) {
      return false;
    }
    return type == int.class ? (Object) 0 : null;
  }

  private static <T> T proxy(Class<T> type, InvocationHandler handler) {
    return type.cast(
        Proxy.newProxyInstance(
            JdbcSignerKeyRepositoryPagesTest.class.getClassLoader(),
            new Class<?>[] {type},
            handler));
  }
}
