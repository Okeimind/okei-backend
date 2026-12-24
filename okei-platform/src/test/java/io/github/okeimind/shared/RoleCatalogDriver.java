package io.github.okeimind.shared;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Driver JDBC de teste que só responde às consultas de papel da conferência da subida, para os
 * testes de contexto sem Docker. O papel é o usuário da conexão. Qualquer outro comando falha, como
 * num banco fora do ar.
 *
 * <p>A URL é {@code jdbc:okei-catalog:<nome>}, com o que o catálogo diz do papel depois do {@code
 * ?}, separado por {@code &}: {@code attribute=BYPASSRLS}, {@code memberOf=app_migrator}, {@code
 * member=<papel dono>/<membro>}. {@code connect=refused} e {@code query=refused} falham na conexão
 * e na consulta, com a URL, o usuário e a senha na mensagem, o pior caso de um driver.
 */
public final class RoleCatalogDriver implements Driver {

  public static final String PREFIX = "jdbc:okei-catalog:";

  static {
    try {
      DriverManager.registerDriver(new RoleCatalogDriver());
    } catch (SQLException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  @Override
  public boolean acceptsURL(String url) {
    return url.startsWith(PREFIX);
  }

  @Override
  public Connection connect(String url, Properties info) throws SQLException {
    if (!acceptsURL(url)) {
      return null;
    }
    Map<String, List<String>> catalog = catalogOf(url);
    String told = url + " " + info.getProperty("user") + " " + info.getProperty("password");
    if (catalog.containsKey("connect")) {
      throw new SQLException("connection refused: " + told, "08001");
    }
    boolean[] closed = new boolean[1];
    return proxy(
        Connection.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "createStatement" -> statement(Statement.class, catalog, info, told, null);
              case "prepareStatement" ->
                  statement(PreparedStatement.class, catalog, info, told, (String) args[0]);
              case "close" -> {
                closed[0] = true;
                yield null;
              }
              case "isClosed" -> closed[0];
              case "isValid", "getAutoCommit" -> true;
              default -> neutral(method.getReturnType());
            });
  }

  private static <T extends Statement> T statement(
      Class<T> type, Map<String, List<String>> catalog, Properties info, String told, String sql) {
    return proxy(
        type,
        (proxy, method, args) -> {
          if (!method.getName().startsWith("execute")) {
            return neutral(method.getReturnType());
          }
          String command = args == null ? sql : (String) args[0];
          if (catalog.containsKey("query")) {
            throw new SQLException("query refused: " + told, "42501");
          }
          return rows(command, catalog, info.getProperty("user"));
        });
  }

  private static ResultSet rows(String sql, Map<String, List<String>> catalog, String user)
      throws SQLException {
    if (sql.contains("rolbypassrls")) {
      return resultSet(List.<List<String>>of(List.of(user)), values(catalog, "attribute"));
    }
    if (sql.contains("pg_auth_members") && sql.contains("ANY (?)")) {
      return resultSet(
          values(catalog, "member").stream().map(pair -> List.of(pair.split("/"))).toList(),
          List.of());
    }
    if (sql.contains("pg_auth_members")) {
      return resultSet(values(catalog, "memberOf").stream().map(List::of).toList(), List.of());
    }
    throw new SQLException("no such database", "08001");
  }

  private static ResultSet resultSet(List<List<String>> rows, List<String> trueColumns) {
    int[] current = {-1};
    return proxy(
        ResultSet.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "next" -> ++current[0] < rows.size();
              case "getString" -> rows.get(current[0]).get((Integer) args[0] - 1);
              case "getBoolean" -> trueColumns.contains(args[0]);
              default -> neutral(method.getReturnType());
            });
  }

  private static Map<String, List<String>> catalogOf(String url) {
    int query = url.indexOf('?');
    return query < 0
        ? Map.of()
        : Arrays.stream(url.substring(query + 1).split("&"))
            .filter(pair -> pair.contains("="))
            .map(pair -> pair.split("=", 2))
            .collect(
                Collectors.groupingBy(
                    pair -> pair[0],
                    Collectors.mapping(pair -> pair[1], Collectors.toCollection(ArrayList::new))));
  }

  private static List<String> values(Map<String, List<String>> catalog, String name) {
    return Stream.ofNullable(catalog.get(name)).flatMap(List::stream).toList();
  }

  private static Object neutral(Class<?> type) {
    if (type == boolean.class) {
      return false;
    }
    if (type == int.class) {
      return 0;
    }
    return type == long.class ? (Object) 0L : null;
  }

  private static <T> T proxy(Class<T> type, InvocationHandler handler) {
    return type.cast(
        Proxy.newProxyInstance(
            RoleCatalogDriver.class.getClassLoader(), new Class<?>[] {type}, handler));
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
    return new DriverPropertyInfo[0];
  }

  @Override
  public int getMajorVersion() {
    return 1;
  }

  @Override
  public int getMinorVersion() {
    return 0;
  }

  @Override
  public boolean jdbcCompliant() {
    return false;
  }

  @Override
  public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException {
    throw new SQLFeatureNotSupportedException();
  }
}
