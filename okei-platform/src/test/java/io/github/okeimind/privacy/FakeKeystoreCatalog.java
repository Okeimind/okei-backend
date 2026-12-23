package io.github.okeimind.privacy;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;

/**
 * Keystore falso, sem banco, para a varredura de log dos caminhos de falha da reescrita por
 * partição e da verificação de partições. O catálogo lista quatro partições: a 0 perde a trava, a 1
 * copia tupla morta, a 2 tem a sessão derrubada pelo servidor e a 3 tem estatística de coluna
 * secreta. A verificação vê a partição 1 sem {@code STATISTICS 0} e sem {@code MAINTAIN}, a 2 com
 * privilégio do {@code ks_app}, e os restos 4 a 15 sem partição. A mensagem de cada erro do
 * servidor traz o canário, como o detalhe do PostgreSQL traria a linha. O catálogo também tem um
 * gatilho a mais na {@code kek}, uma regra na {@code tombstone_log} e uma função {@code SECURITY
 * DEFINER} a mais do {@code ks_maintainer}, com os nomes dados, e a {@code destroy_signer_key} com
 * o corpo dado e outro {@code search_path}.
 */
final class FakeKeystoreCatalog {

  /** {@code proconfig} trocado da {@code destroy_signer_key} do catálogo falso. */
  static final String SWAPPED_CONFIG = "search_path=public, pg_catalog, pg_temp";

  private final String canary;
  private final String triggerName;
  private final String destroyBody;
  private final String ruleName;
  private final String functionName;
  private final AtomicLong filenodes = new AtomicLong(1000);

  FakeKeystoreCatalog(String canary) {
    this(
        canary,
        "okei_extra_trigger",
        "\nBEGIN\n  RETURN false;\nEND\n",
        "okei_extra_rule",
        "okei_extra_function");
  }

  FakeKeystoreCatalog(
      String canary, String triggerName, String destroyBody, String ruleName, String functionName) {
    this.canary = canary;
    this.triggerName = triggerName;
    this.destroyBody = destroyBody;
    this.ruleName = ruleName;
    this.functionName = functionName;
  }

  DataSource dataSource() {
    return proxy(
        DataSource.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "getConnection" -> connection();
              case "toString" -> "FakeKeystoreCatalog";
              default -> throw new UnsupportedOperationException(method.getName());
            });
  }

  private Connection connection() {
    return proxy(
        Connection.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "prepareStatement" -> prepared((String) args[0]);
              case "createStatement" -> statement();
              case "createArrayOf" -> proxy(Array.class, (p, m, a) -> null);
              case "setAutoCommit", "close", "commit", "rollback" -> null;
              case "toString" -> "connection";
              default -> throw new UnsupportedOperationException(method.getName());
            });
  }

  private PreparedStatement prepared(String sql) {
    List<Object[]> rows = rowsFor(sql);
    return proxy(
        PreparedStatement.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "executeQuery" -> {
                if (sql.contains("secret_column_statistics") && rows.isEmpty()) {
                  yield resultSet(List.<Object[]>of(new Object[] {0}));
                }
                yield resultSet(rows);
              }
              case "executeUpdate" -> 1;
              case "close" -> null;
              default -> {
                if (method.getName().startsWith("set")) {
                  if (sql.contains("secret_column_statistics")
                      && args.length > 1
                      && "public.signer_key_p03".equals(args[1])) {
                    rows.add(new Object[] {2});
                  }
                  yield null;
                }
                throw new UnsupportedOperationException(method.getName());
              }
            });
  }

  private List<Object[]> rowsFor(String sql) {
    List<Object[]> rows = new ArrayList<>();
    if (sql.contains("rulename")) {
      // Uma regra na tombstone_log, com o nome dado.
      rows.add(new Object[] {"tombstone_log", "tombstone_log", null, ruleName});
    } else if (sql.contains("maintainer_functions")) {
      // As duas da migração e uma função a mais que o ks_maintainer executa.
      rows.add(new Object[] {"public.secret_column_statistics()"});
      rows.add(new Object[] {"public.secret_column_statistics(2205)"});
      rows.add(new Object[] {"public." + functionName + "()"});
    } else if (sql.contains("pg_trigger")) {
      // Os dois gatilhos da tombstone_log e um a mais na kek, com o nome dado.
      rows.add(
          new Object[] {
            "tombstone_log",
            "tombstone_log",
            null,
            "tombstone_log_append_only",
            27,
            "O",
            true,
            "public.tombstone_log_append_only()"
          });
      rows.add(
          new Object[] {
            "tombstone_log",
            "tombstone_log",
            null,
            "tombstone_log_no_truncate",
            34,
            "O",
            true,
            "public.tombstone_log_append_only()"
          });
      rows.add(
          new Object[] {
            "kek", "kek", null, triggerName, 5, "O", true, "public." + triggerName + "()"
          });
    } else if (sql.contains("prosrc")) {
      rows.add(new Object[] {destroyBody, true, new String[] {SWAPPED_CONFIG}, "ks_migrator"});
    } else if (sql.contains("pg_db_role_setting")) {
      // O ks_app perdeu o ajuste de plano: alerta próprio.
      rows.add(new Object[] {false});
    } else if (sql.contains("has_table_privilege")) {
      rows.add(parent());
      rows.add(row("signer_key_p00", 0, "ks_migrator", true, true, false, true));
      rows.add(row("signer_key_p01", 1, "ks_migrator", false, true, false, false));
      rows.add(row("signer_key_p02", 2, "ks_migrator", true, true, true, true));
      rows.add(row("signer_key_p03", 3, "ks_migrator", true, true, false, true));
    } else if (sql.contains("pg_inherits")) {
      for (int remainder = 0; remainder < 4; remainder++) {
        rows.add(
            new Object[] {
              "signer_key_p0" + remainder,
              "{PARTITIONBOUNDSPEC :strategy h :is_default false :modulus 16 :remainder "
                  + remainder
                  + " :listdatums <>}",
              "public.signer_key_p0" + remainder
            });
      }
    } else if (sql.contains("FROM public.signer_key_rewrite")) {
      Timestamp old = Timestamp.from(Instant.parse("2026-12-11T03:00:00Z"));
      for (int remainder = 0; remainder < 16; remainder++) {
        rows.add(new Object[] {remainder, old, old, 2, "lock_timeout"});
      }
    } else if (sql.contains("pg_relation_filenode")) {
      rows.add(new Object[] {filenodes.incrementAndGet()});
    }
    return rows;
  }

  private static Object[] row(
      String table,
      int remainder,
      String owner,
      boolean statistics,
      boolean primaryKey,
      boolean appPrivilege,
      boolean maintain) {
    return new Object[] {
      false,
      table,
      "{PARTITIONBOUNDSPEC :strategy h :is_default false :modulus 16 :remainder "
          + remainder
          + " :listdatums <>}",
      owner,
      statistics,
      primaryKey,
      maintain ? new String[] {"ks_maintainer MAINTAIN"} : new String[0],
      appPrivilege ? new String[] {"ks_app wrapped_key UPDATE"} : new String[0],
      false,
      appPrivilege,
      maintain,
      false,
      false,
      false,
      false,
      false,
      false
    };
  }

  /** A pai com um grant de coluna a mais ao ks_app. */
  private static Object[] parent() {
    return new Object[] {
      true,
      "signer_key",
      null,
      "ks_migrator",
      true,
      true,
      new String[] {"ks_app INSERT", "ks_app SELECT"},
      new String[] {"ks_app account_id UPDATE"},
      false,
      true,
      false,
      false,
      false,
      false,
      false,
      false,
      false
    };
  }

  private Statement statement() {
    SQLWarning[] warnings = new SQLWarning[1];
    return proxy(
        Statement.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "execute" -> {
                String sql = (String) args[0];
                if (sql.contains("signer_key_p00")) {
                  throw new SQLException(
                      "canceling statement due to lock timeout " + canary, "55P03");
                }
                if (sql.contains("signer_key_p01")) {
                  warnings[0] =
                      new SQLWarning(
                          "\"public.signer_key_p01\": found 0 removable\n"
                              + "3 dead row versions cannot be removed yet "
                              + canary);
                }
                if (sql.contains("signer_key_p02")) {
                  throw new SQLException(
                      "terminating connection due to administrator command " + canary, "57P01");
                }
                yield false;
              }
              case "getWarnings" -> warnings[0];
              case "close" -> null;
              default -> throw new UnsupportedOperationException(method.getName());
            });
  }

  private static ResultSet resultSet(List<Object[]> rows) {
    int[] cursor = {-1};
    return proxy(
        ResultSet.class,
        (proxy, method, args) -> {
          String name = method.getName();
          if (name.equals("next")) {
            return ++cursor[0] < rows.size();
          }
          if (name.equals("close")) {
            return null;
          }
          Object value = rows.get(cursor[0])[(Integer) args[0] - 1];
          return switch (name) {
            case "getString" -> value == null ? null : value.toString();
            case "getBoolean" -> (Boolean) value;
            case "getInt" -> ((Number) value).intValue();
            case "getLong" -> ((Number) value).longValue();
            case "getTimestamp" -> (Timestamp) value;
            case "getArray" ->
                value == null
                    ? null
                    : proxy(
                        Array.class, (p, m, a) -> m.getName().equals("getArray") ? value : null);
            default -> throw new UnsupportedOperationException(name);
          };
        });
  }

  @SuppressWarnings("unchecked")
  private static <T> T proxy(Class<T> type, InvocationHandler handler) {
    return (T)
        Proxy.newProxyInstance(
            FakeKeystoreCatalog.class.getClassLoader(), new Class<?>[] {type}, handler);
  }
}
