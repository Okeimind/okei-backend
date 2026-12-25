package io.github.okeimind.shared;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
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
 * testes de contexto sem Docker. O papel é o usuário da conexão, até um {@code SET ROLE} ou {@code
 * SET SESSION AUTHORIZATION}. Qualquer outro comando falha, como num banco fora do ar.
 *
 * <p>A URL é {@code jdbc:okei-catalog:<nome>}, com o que o catálogo diz do papel depois do {@code
 * ?}, separado por {@code &}: {@code attribute=BYPASSRLS}, {@code memberOf=app_migrator}, {@code
 * member=<papel dono>/<membro>}, {@code ownerAttribute=<papel dono>/<atributo>}, {@code
 * ownerWithout=<papel dono>/<atributo>}, {@code ownerAbsent=<papel dono>} e {@code
 * ownerMemberOf=<papel dono>/<papel>}. Com {@code role=<papel>}, a sessão continua do usuário e age
 * com outro papel; com {@code session=<papel>}, só o {@code session_user} muda. {@code
 * catalog=empty} não traz a linha do papel, e {@code activity=empty}, a da sessão. {@code
 * statementTimeout=<milissegundos>} é o prazo que o servidor dá à conexão, 100 se faltar.
 *
 * <p>{@code connect=refused}, {@code query=refused} e {@code query=broken} falham na conexão e na
 * consulta, a última com uma exceção que não é de SQL, e com a URL, o usuário e a senha na
 * mensagem, o pior caso de um driver.
 */
public final class RoleCatalogDriver implements Driver {

  public static final String PREFIX = "jdbc:okei-catalog:";

  /** Os papéis donos como as migrações os deixam, com os atributos. */
  private static final Map<String, List<String>> OWNERS =
      Map.of(
          "app_migrator", List.of("LOGIN"),
          "app_bootstrap", List.of("BYPASSRLS"),
          "app_queue", List.of(),
          "ks_migrator", List.of("LOGIN"));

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
    String user = info.getProperty("user");
    // O papel com que a sessão age e o dono dela.
    String[] names = {
      catalog.getOrDefault("role", List.of(user)).getFirst(),
      catalog.getOrDefault("session", List.of(user)).getFirst()
    };
    return proxy(
        Connection.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "createStatement" ->
                  statement(Statement.class, catalog, info, told, null, names);
              case "prepareStatement" ->
                  statement(PreparedStatement.class, catalog, info, told, (String) args[0], names);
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
      Class<T> type,
      Map<String, List<String>> catalog,
      Properties info,
      String told,
      String sql,
      String[] names) {
    return proxy(
        type,
        (proxy, method, args) -> {
          if (!method.getName().startsWith("execute")) {
            return neutral(method.getReturnType());
          }
          String command = args == null ? sql : (String) args[0];
          if (values(catalog, "query").contains("broken")) {
            throw new IllegalStateException("query broken: " + told);
          }
          if (catalog.containsKey("query")) {
            throw new SQLException("query refused: " + told, "42501");
          }
          if (command.startsWith("SET ROLE ")) {
            names[0] = command.substring("SET ROLE ".length());
            return false;
          }
          if (command.startsWith("SET SESSION AUTHORIZATION ")) {
            Arrays.fill(names, command.substring("SET SESSION AUTHORIZATION ".length()));
            return false;
          }
          return rows(command, catalog, info.getProperty("user"), names);
        });
  }

  private static ResultSet rows(
      String sql, Map<String, List<String>> catalog, String user, String[] names)
      throws SQLException {
    if (sql.contains("session_user")) {
      String login = catalog.containsKey("activity") ? null : user;
      return resultSet(List.<List<String>>of(Arrays.asList(names[0], names[1], login)));
    }
    String role = names[0];
    if (sql.contains("statement_timeout")) {
      return resultSet(
          List.of(
              List.of(role, catalog.getOrDefault("statementTimeout", List.of("100")).getFirst())));
    }
    if (sql.contains("rolbypassrls")) {
      List<List<String>> rows = new ArrayList<>();
      if (!catalog.containsKey("catalog")) {
        rows.add(Stream.concat(Stream.of(role), values(catalog, "attribute").stream()).toList());
      }
      List<List<String>> extra = pairs(catalog, "ownerAttribute");
      List<List<String>> missing = pairs(catalog, "ownerWithout");
      OWNERS.forEach((owner, attributes) -> {
        if (values(catalog, "ownerAbsent").contains(owner)) {
          return;
        }
        List<String> row = new ArrayList<>(List.of(owner));
        row.addAll(attributes);
        extra.stream().filter(pair -> pair.get(0).equals(owner)).forEach(p -> row.add(p.get(1)));
        missing.stream()
            .filter(pair -> pair.get(0).equals(owner))
            .forEach(p -> row.remove(p.get(1)));
        rows.add(row);
      });
      return resultSet(rows);
    }
    if (sql.contains("owner.rolname")) {
      return resultSet(pairs(catalog, "member"));
    }
    if (sql.contains("pg_auth_members")) {
      List<List<String>> rows = new ArrayList<>(pairs(catalog, "ownerMemberOf"));
      values(catalog, "memberOf").forEach(granted -> rows.add(List.of(role, granted)));
      return resultSet(rows);
    }
    throw new SQLException("no such database", "08001");
  }

  private static List<List<String>> pairs(Map<String, List<String>> catalog, String name) {
    return values(catalog, name).stream().map(pair -> List.of(pair.split("/"))).toList();
  }

  /** Linhas de textos; a coluna de atributo é verdadeira quando a linha traz o nome dela. */
  private static ResultSet resultSet(List<List<String>> rows) {
    int[] current = {-1};
    return proxy(
        ResultSet.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "next" -> ++current[0] < rows.size();
              case "getString" -> rows.get(current[0]).get((Integer) args[0] - 1);
              case "getBoolean" -> rows.get(current[0]).contains((String) args[0]);
              case "getMetaData" -> columns(rows.getFirst().size());
              default -> neutral(method.getReturnType());
            });
  }

  private static ResultSetMetaData columns(int count) {
    return proxy(
        ResultSetMetaData.class,
        (proxy, method, args) ->
            method.getName().equals("getColumnCount") ? count : neutral(method.getReturnType()));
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
