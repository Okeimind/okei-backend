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
 * O papel de uma conexão, lido do catálogo do PostgreSQL por ela mesma: com que nome ela age e
 * quais outros nomes a sessão tem, o poder desse papel, o dos papéis donos do banco e os membros
 * diretos deles.
 *
 * @param name o papel com que a conexão age ({@code current_user})
 * @param otherNames os outros nomes da mesma sessão, vazio se ela entrou com o papel com que age
 * @param power o poder de {@code name}
 * @param ownerPower o poder de cada papel dono que existe no cluster
 * @param ownerMembers os membros diretos de cada papel dono que tem algum
 */
record ConnectionRole(
    String name,
    SortedSet<String> otherNames,
    Power power,
    SortedMap<String, Power> ownerPower,
    SortedMap<String, SortedSet<String>> ownerMembers) {

  /** O que amplia o poder de um papel: os atributos e os papéis de que é membro direto. */
  record Power(SortedSet<String> attributes, SortedSet<String> memberOf) {
    Power() {
      this(new TreeSet<>(), new TreeSet<>());
    }
  }

  /** O nome com que a conexão age e os outros nomes da sessão. */
  private record Identity(String name, SortedSet<String> otherNames) {}

  private static final int QUERY_TIMEOUT_SECONDS = 10;

  private static final Set<String> ATTRIBUTES =
      Set.of("LOGIN", "SUPERUSER", "BYPASSRLS", "REPLICATION", "CREATEROLE", "CREATEDB");

  /**
   * A primeira coluna é o papel com que a conexão age, e cada uma das outras, uma fonte de quem
   * entrou. O {@code session_user} mostra a troca por {@code SET ROLE}, mas um superusuário troca a
   * autorização da sessão, e ele muda junto; o {@code usename} da atividade continua sendo quem
   * entrou.
   */
  private static final String IDENTITY =
      """
      SELECT current_user,
             session_user,
             (SELECT a.usename
                FROM pg_catalog.pg_stat_activity a
               WHERE a.pid = pg_catalog.pg_backend_pid())
      """;

  private static final String ATTRIBUTES_OF =
      """
      SELECT rolname,
             rolcanlogin AS "LOGIN",
             rolsuper AS "SUPERUSER",
             rolbypassrls AS "BYPASSRLS",
             rolreplication AS "REPLICATION",
             rolcreaterole AS "CREATEROLE",
             rolcreatedb AS "CREATEDB"
        FROM pg_catalog.pg_roles
       WHERE rolname = ANY (?)
      """;

  // Qualquer opção da concessão conta, também a que só tem ADMIN: com ela o papel se dá o resto.
  private static final String MEMBERSHIPS =
      """
      SELECT DISTINCT member.rolname, granted.rolname
        FROM pg_catalog.pg_auth_members m
        JOIN pg_catalog.pg_roles member ON member.oid = m.member
        JOIN pg_catalog.pg_roles granted ON granted.oid = m.roleid
       WHERE member.rolname = ANY (?)
      """;

  private static final String OWNER_MEMBERS =
      """
      SELECT DISTINCT owner.rolname, member.rolname
        FROM pg_catalog.pg_auth_members m
        JOIN pg_catalog.pg_roles owner ON owner.oid = m.roleid
        JOIN pg_catalog.pg_roles member ON member.oid = m.member
       WHERE owner.rolname = ANY (?)
      """;

  /** Lê o papel de {@code connection} e o poder e os membros de cada um dos {@code owners}. */
  static ConnectionRole read(Connection connection, Set<String> owners) throws SQLException {
    Identity identity = identity(connection);
    SortedSet<String> roles = new TreeSet<>(owners);
    roles.add(identity.name());
    SortedMap<String, Power> power = power(connection, roles);
    Power own = power.get(identity.name());
    if (own == null) {
      throw new SQLException("no row for the current role");
    }
    power.keySet().retainAll(owners);
    return new ConnectionRole(
        identity.name(),
        identity.otherNames(),
        own,
        power,
        pairs(connection, OWNER_MEMBERS, owners));
  }

  private static Identity identity(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
      try (ResultSet result = statement.executeQuery(IDENTITY)) {
        result.next();
        String name = result.getString(1);
        SortedSet<String> others = new TreeSet<>();
        for (int source = 2; source <= result.getMetaData().getColumnCount(); source++) {
          String other = result.getString(source);
          if (other == null) {
            throw new SQLException("the session has no user");
          }
          if (!other.equals(name)) {
            others.add(other);
          }
        }
        return new Identity(name, others);
      }
    }
  }

  private static SortedMap<String, Power> power(Connection connection, Set<String> roles)
      throws SQLException {
    SortedMap<String, Power> power = new TreeMap<>();
    try (PreparedStatement statement = prepare(connection, ATTRIBUTES_OF, roles);
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        Power role = new Power();
        for (String attribute : ATTRIBUTES) {
          if (result.getBoolean(attribute)) {
            role.attributes().add(attribute);
          }
        }
        power.put(result.getString(1), role);
      }
    }
    pairs(connection, MEMBERSHIPS, roles)
        .forEach((member, granted) ->
            power.computeIfAbsent(member, role -> new Power()).memberOf().addAll(granted));
    return power;
  }

  /** O resultado de uma consulta de dois nomes, agrupado pelo primeiro. */
  private static SortedMap<String, SortedSet<String>> pairs(
      Connection connection, String sql, Set<String> roles) throws SQLException {
    SortedMap<String, SortedSet<String>> pairs = new TreeMap<>();
    try (PreparedStatement statement = prepare(connection, sql, roles);
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        pairs
            .computeIfAbsent(result.getString(1), name -> new TreeSet<>())
            .add(result.getString(2));
      }
    }
    return pairs;
  }

  private static PreparedStatement prepare(Connection connection, String sql, Set<String> roles)
      throws SQLException {
    PreparedStatement statement = connection.prepareStatement(sql);
    statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    Array names = connection.createArrayOf("text", roles.toArray());
    statement.setArray(1, names);
    return statement;
  }
}
