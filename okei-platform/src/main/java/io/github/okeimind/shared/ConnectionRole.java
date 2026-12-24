package io.github.okeimind.shared;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * O papel de uma conexão, lido do catálogo do PostgreSQL por ela mesma: o nome, os atributos que
 * ampliam poder, os papéis de que é membro direto e os membros diretos dos papéis donos do banco.
 */
record ConnectionRole(
    String name,
    SortedSet<String> attributes,
    SortedSet<String> memberOf,
    SortedMap<String, SortedSet<String>> ownerMembers) {

  private static final int QUERY_TIMEOUT_SECONDS = 10;

  private static final Set<String> ATTRIBUTES =
      Set.of("SUPERUSER", "BYPASSRLS", "REPLICATION", "CREATEROLE", "CREATEDB");

  private static final String ROLE =
      """
      SELECT rolname,
             rolsuper AS "SUPERUSER",
             rolbypassrls AS "BYPASSRLS",
             rolreplication AS "REPLICATION",
             rolcreaterole AS "CREATEROLE",
             rolcreatedb AS "CREATEDB"
        FROM pg_catalog.pg_roles
       WHERE rolname = current_user
      """;

  // Qualquer opção da concessão conta, também a que só tem ADMIN: com ela o papel se dá o resto.
  private static final String MEMBERSHIPS =
      """
      SELECT DISTINCT granted.rolname
        FROM pg_catalog.pg_auth_members m
        JOIN pg_catalog.pg_roles member ON member.oid = m.member
        JOIN pg_catalog.pg_roles granted ON granted.oid = m.roleid
       WHERE member.rolname = current_user
      """;

  private static final String OWNER_MEMBERS =
      """
      SELECT DISTINCT owner.rolname, member.rolname
        FROM pg_catalog.pg_auth_members m
        JOIN pg_catalog.pg_roles owner ON owner.oid = m.roleid
        JOIN pg_catalog.pg_roles member ON member.oid = m.member
       WHERE owner.rolname = ANY (?)
      """;

  /** Lê o papel de {@code connection} e os membros de cada um dos {@code owners}. */
  static ConnectionRole read(Connection connection, Set<String> owners) throws SQLException {
    String name;
    SortedSet<String> attributes = new TreeSet<>();
    SortedSet<String> memberOf = new TreeSet<>();
    try (Statement statement = connection.createStatement()) {
      statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
      try (ResultSet result = statement.executeQuery(ROLE)) {
        if (!result.next()) {
          throw new SQLException("no row for the current role");
        }
        name = result.getString(1);
        for (String attribute : ATTRIBUTES) {
          if (result.getBoolean(attribute)) {
            attributes.add(attribute);
          }
        }
      }
      try (ResultSet result = statement.executeQuery(MEMBERSHIPS)) {
        while (result.next()) {
          memberOf.add(result.getString(1));
        }
      }
    }
    return new ConnectionRole(name, attributes, memberOf, ownerMembers(connection, owners));
  }

  private static SortedMap<String, SortedSet<String>> ownerMembers(
      Connection connection, Set<String> owners) throws SQLException {
    SortedMap<String, SortedSet<String>> members = new TreeMap<>();
    try (PreparedStatement statement = connection.prepareStatement(OWNER_MEMBERS)) {
      statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
      Array names = connection.createArrayOf("text", owners.toArray());
      statement.setArray(1, names);
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          members
              .computeIfAbsent(result.getString(1), owner -> new TreeSet<>())
              .add(result.getString(2));
        }
      }
    }
    return members;
  }
}
