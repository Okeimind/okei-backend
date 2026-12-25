package io.github.okeimind.ops.internal.guard;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;

import io.github.okeimind.ops.internal.guard.MainTriggers.Trigger;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.mockito.Mockito;

/**
 * O catálogo como o driver o entrega, sem banco: os gatilhos da lista do teste e as funções com o
 * corpo escrito nas migrações. Cada teste muda uma linha e confere o que a verificação aponta. O
 * catálogo de um PostgreSQL de verdade é lido nos testes com contêiner.
 */
final class SimulatedCatalog {

  /** Uma linha do {@code pg_trigger} com a função dela. */
  record TriggerRow(Trigger trigger, boolean conditional) {}

  /** Uma linha do {@code pg_proc}, com o nome e os tipos dos argumentos. */
  record FunctionRow(
      String signature, @Nullable String body, boolean definer, List<String> config, String owner) {

    String name() {
      return signature.substring(0, signature.indexOf('('));
    }
  }

  /** Uma linha do {@code pg_rewrite}, com o nome e o {@code relkind} da tabela dela. */
  record RuleRow(String table, String kind, String rule) {}

  /**
   * Um papel que a conferência olha: se ele é, ou alcança, um superusuário, e se tem, ou alcança, o
   * privilégio no parâmetro.
   */
  record RoleRow(String name, boolean superuser, boolean parameter) {}

  private static final Pattern FUNCTION =
      Pattern.compile(
          "CREATE FUNCTION public\\.(\\w+)\\([^)]*\\).*?AS \\$\\$(.*?)\\$\\$;", Pattern.DOTALL);

  /** {@code V2} antes de {@code V10}. */
  private static final Comparator<Path> BY_VERSION =
      Comparator.comparingInt((Path file) ->
              Integer.parseInt(file.getFileName().toString().replaceAll("^V(\\d+)__.*|.*", "0$1")))
          .thenComparing(Path::getFileName);

  final Map<String, TriggerRow> triggers = new TreeMap<>();
  final Map<String, FunctionRow> functions = new TreeMap<>();

  /** As regras de {@code public}: numa cadeia sem visão, nenhuma. */
  final List<RuleRow> rules = new ArrayList<>();

  /** Os papéis que o banco devolve à consulta deles. */
  final List<RoleRow> roles = new ArrayList<>();

  /** Os comandos que a verificação mandou, na ordem. */
  final List<String> statements = new ArrayList<>();

  /** Quando não é nulo, toda consulta falha com ela. */
  @Nullable SQLException failure;

  static SimulatedCatalog migrated() {
    SimulatedCatalog catalog = new SimulatedCatalog();
    for (Trigger trigger : MainTriggerExpectations.triggers()) {
      catalog.put(trigger);
    }
    Map<String, String> bodies = bodies();
    for (MainTriggers.Function function : MainTriggerExpectations.functions()) {
      catalog.functions.put(
          function.name(),
          new FunctionRow(
              function.signature(),
              bodies.get(function.name()),
              function.definer(),
              function.config(),
              function.owner()));
    }
    catalog.roles.add(new RoleRow("app_worker", false, false));
    catalog.roles.add(new RoleRow("administrator", false, false));
    return catalog;
  }

  void put(Trigger trigger) {
    triggers.put(trigger.name() + " on " + trigger.table(), new TriggerRow(trigger, false));
  }

  /** O corpo de cada função das migrações, na ordem delas: fica o último. */
  static Map<String, String> bodies() {
    Path migrations =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .resolve("src/main/resources/db/migration");
    Map<String, String> bodies = new TreeMap<>();
    try (Stream<Path> files = Files.list(migrations)) {
      for (Path file : files.sorted(BY_VERSION).toList()) {
        try (InputStream content = Files.newInputStream(file)) {
          Matcher functions =
              FUNCTION.matcher(new String(content.readAllBytes(), StandardCharsets.UTF_8));
          while (functions.find()) {
            bodies.put(functions.group(1), functions.group(2));
          }
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bodies;
  }

  DataSource dataSource() {
    try {
      DataSource dataSource = Mockito.mock(DataSource.class);
      Mockito.when(dataSource.getConnection()).thenAnswer(call -> connection());
      return dataSource;
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private Connection connection() throws SQLException {
    Connection connection = Mockito.mock(Connection.class);
    Mockito.when(connection.createArrayOf(anyString(), any()))
        .thenAnswer(call -> array((Object[]) call.getArgument(1)));
    Mockito.when(connection.prepareStatement(anyString()))
        .thenAnswer(call -> statement(call.getArgument(0)));
    return connection;
  }

  private PreparedStatement statement(String sql) throws SQLException {
    statements.add(sql);
    PreparedStatement statement = Mockito.mock(PreparedStatement.class);
    List<Object> names = new ArrayList<>();
    Mockito.doAnswer(
            call -> {
              names.addAll(List.of((Object[]) ((Array) call.getArgument(1)).getArray()));
              return null;
            })
        .when(statement)
        .setArray(anyInt(), any());
    Mockito.when(statement.executeQuery())
        .thenAnswer(call -> {
          if (failure != null) {
            throw failure;
          }
          return result(rows(sql, names));
        });
    return statement;
  }

  private List<Object[]> rows(String sql, List<Object> names) throws SQLException {
    if (sql.contains("pg_catalog.pg_trigger")) {
      return triggers(names);
    }
    if (sql.contains("pg_catalog.pg_rewrite")) {
      return rules.stream().map(row -> new Object[] {row.table(), row.kind(), row.rule()}).toList();
    }
    if (sql.contains("pg_catalog.has_parameter_privilege(")) {
      return roles.stream().map(row -> new Object[] {row.superuser(), row.parameter()}).toList();
    }
    return functions(names);
  }

  private List<Object[]> triggers(List<Object> tables) throws SQLException {
    List<Object[]> rows = new ArrayList<>();
    for (TriggerRow row : triggers.values()) {
      Trigger trigger = row.trigger();
      if (tables.contains(trigger.table())) {
        String firing = trigger.firing();
        String function = trigger.function();
        rows.add(
            new Object[] {
              trigger.table(),
              trigger.name(),
              type(firing),
              trigger.enabled(),
              firing.contains("DEFERRABLE"),
              firing.contains("INITIALLY DEFERRED"),
              firing.startsWith("CONSTRAINT") ? 20_000L : 0L,
              row.conditional(),
              0,
              0,
              function.substring(0, function.indexOf('.')),
              function.substring(function.indexOf('.') + 1, function.indexOf('(')),
              ""
            });
      }
    }
    return rows;
  }

  private static int type(String firing) {
    return (firing.contains("ROW") ? 1 : 0)
        | (firing.contains("BEFORE") ? 2 : 0)
        | (firing.contains("INSERT") ? 4 : 0)
        | (firing.contains("DELETE") ? 8 : 0)
        | (firing.contains("UPDATE") ? 16 : 0)
        | (firing.contains("TRUNCATE") ? 32 : 0);
  }

  private List<Object[]> functions(List<Object> names) throws SQLException {
    List<Object[]> rows = new ArrayList<>();
    for (FunctionRow row : functions.values()) {
      if (names.contains(row.name())) {
        rows.add(
            new Object[] {
              row.name(),
              row.signature().substring(row.name().length() + 1, row.signature().length() - 1),
              row.body(),
              row.definer(),
              array(row.config().toArray(String[]::new)),
              row.owner()
            });
      }
    }
    return rows;
  }

  private static Array array(Object[] values) throws SQLException {
    Array array = Mockito.mock(Array.class);
    Mockito.when(array.getArray()).thenReturn(values);
    return array;
  }

  private static ResultSet result(List<Object[]> rows) throws SQLException {
    ResultSet result = Mockito.mock(ResultSet.class);
    int[] current = {-1};
    Mockito.when(result.next()).thenAnswer(call -> ++current[0] < rows.size());
    Mockito.when(result.getString(anyInt()))
        .thenAnswer(call -> rows.get(current[0])[(int) call.getArgument(0) - 1]);
    Mockito.when(result.getInt(anyInt()))
        .thenAnswer(call -> rows.get(current[0])[(int) call.getArgument(0) - 1]);
    Mockito.when(result.getLong(anyInt()))
        .thenAnswer(call -> rows.get(current[0])[(int) call.getArgument(0) - 1]);
    Mockito.when(result.getBoolean(anyInt()))
        .thenAnswer(call -> rows.get(current[0])[(int) call.getArgument(0) - 1]);
    Mockito.when(result.getArray(anyInt()))
        .thenAnswer(call -> rows.get(current[0])[(int) call.getArgument(0) - 1]);
    return result;
  }
}
