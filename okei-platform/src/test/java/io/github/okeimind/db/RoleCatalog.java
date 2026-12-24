package io.github.okeimind.db;

import io.github.okeimind.shared.ExpectedRoleMemberships;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Filiações e privilégios de schema dos papéis, lidos do catálogo do cluster. */
final class RoleCatalog {

  private RoleCatalog() {}

  /**
   * Diferenças entre a filiação direta de cada papel com o prefixo e a lista do código: {@code
   * "app_api é membro de x"} para a que sobra e {@code "app_api não é membro de x"} para a que
   * falta. Papel fora da lista também aparece.
   */
  static List<String> membershipDifferences(Connection connection, String prefix)
      throws SQLException {
    Map<String, Set<String>> actual = new TreeMap<>();
    List<String> differences = new ArrayList<>();
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            SELECT r.rolname, granted.rolname
              FROM pg_catalog.pg_roles r
              LEFT JOIN pg_catalog.pg_auth_members m ON m.member = r.oid
              LEFT JOIN pg_catalog.pg_roles granted ON granted.oid = m.roleid
             WHERE starts_with(r.rolname, ?)
            """)) {
      statement.setString(1, prefix);
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          Set<String> memberOf =
              actual.computeIfAbsent(result.getString(1), role -> new TreeSet<>());
          if (result.getString(2) != null) {
            memberOf.add(result.getString(2));
          }
        }
      }
    }
    ExpectedRoleMemberships.all()
        .forEach((role, memberOf) -> {
          if (role.startsWith(prefix) && !actual.containsKey(role)) {
            differences.add(role + " não existe");
          }
        });
    actual.forEach((role, memberOf) -> {
      Set<String> expected = ExpectedRoleMemberships.all().get(role);
      if (expected == null) {
        differences.add(role + " não está na lista");
        return;
      }
      memberOf.stream()
          .filter(granted -> !expected.contains(granted))
          .forEach(granted -> differences.add(role + " é membro de " + granted));
      expected.stream()
          .filter(granted -> !memberOf.contains(granted))
          .forEach(granted -> differences.add(role + " não é membro de " + granted));
    });
    return differences;
  }

  /**
   * Quem é membro de cada papel, com as opções da concessão. Fica de fora só a concessão que o
   * PostgreSQL faz sozinho a quem cria um papel sem ser superusuário: do superusuário de
   * inicialização para {@code migrationUser}, com {@code ADMIN} e sem {@code SET} nem {@code
   * INHERIT}.
   */
  static List<String> membersOf(Connection connection, String migrationUser, String... roles)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            """
            SELECT granted.rolname || ' <- ' || member.rolname || ' set=' || m.set_option
                   || ' inherit=' || m.inherit_option || ' admin=' || m.admin_option
              FROM pg_catalog.pg_auth_members m
              JOIN pg_catalog.pg_roles granted ON granted.oid = m.roleid
              JOIN pg_catalog.pg_roles member ON member.oid = m.member
             WHERE granted.rolname = ANY (?)
               AND NOT (m.grantor = 10 AND member.rolname = ? AND m.admin_option
                        AND NOT m.set_option AND NOT m.inherit_option)
             ORDER BY 1
            """)) {
      statement.setArray(1, connection.createArrayOf("text", roles));
      statement.setString(2, migrationUser);
      return strings(statement);
    }
  }

  /** Papéis com o prefixo que têm {@code CREATE} no schema {@code public}. */
  static List<String> creatorsInPublicSchema(Connection connection, String prefix)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT rolname FROM pg_catalog.pg_roles WHERE starts_with(rolname, ?)"
                + " AND has_schema_privilege(oid, 'public', 'CREATE') ORDER BY 1")) {
      statement.setString(1, prefix);
      return strings(statement);
    }
  }

  private static List<String> strings(PreparedStatement statement) throws SQLException {
    List<String> values = new ArrayList<>();
    try (ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }
}
