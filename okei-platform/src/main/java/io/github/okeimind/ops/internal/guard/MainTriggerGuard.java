package io.github.okeimind.ops.internal.guard;

import io.github.okeimind.ops.internal.guard.MainTriggers.Function;
import io.github.okeimind.ops.internal.guard.MainTriggers.Trigger;
import io.github.okeimind.shared.ExpectedRoleMemberships;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Conferência dos gatilhos de segurança do banco principal, sem tenant, contra a lista fixa {@link
 * MainTriggers}. Quem tem a credencial do dono das tabelas ou do administrador desliga, troca ou
 * remove um gatilho, ou muda o corpo da função dele, e o dado passa a entrar sem a regra; aqui a
 * definição é lida do catálogo e comparada com a das migrações.
 *
 * <p>De cada tabela da lista, confere todo gatilho que não é interno do sistema (os das chaves
 * estrangeiras): um a mais, um a menos ou um diferente é desvio. De cada função dos gatilhos, e de
 * cada uma que elas chamam, confere a definição inteira pelo SHA-256, o {@code SECURITY}, os
 * ajustes e o dono.
 *
 * <p>Confere também os dois caminhos que passam por fora do gatilho sem o tocar: uma regra ({@code
 * CREATE RULE}) em qualquer tabela de {@code public}, e um papel da aplicação, ou o que migra, que
 * possa pôr a sessão em {@code session_replication_role = replica}.
 *
 * <p>Lê só {@code pg_catalog}, que todo papel lê, e nenhuma tabela da aplicação. As junções usam o
 * operador de {@code pg_catalog} pelo nome completo: com outro {@code search_path}, um operador
 * criado em {@code public} poderia esconder uma linha. A comparação é feita aqui, e não no banco.
 *
 * <p>O achado sai no log, na métrica e no retorno com a tabela e o item, sem a definição lida, o
 * corpo, o hash nem o nome do objeto: um nome criado no banco não vai para o log.
 */
public final class MainTriggerGuard {

  /** Alerta de um desvio, com a tabela e o item. */
  public static final String ALERT = "main_trigger_changed";

  /** Gauge por {@code table} e {@code item}: 1 com desvio na última conferência, 0 sem ele. */
  public static final String METRIC = "okei.main.trigger.guard.findings";

  /** Prazo de cada consulta ao catálogo. */
  private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(30);

  /** {@code relkind} da visão e da visão materializada. */
  private static final Set<String> VIEW_KINDS = Set.of("v", "m");

  private static final Logger LOG = LoggerFactory.getLogger(MainTriggerGuard.class);

  /** O que está diferente do esperado. */
  public enum Item {
    /**
     * Gatilho a mais na tabela, ou um da lista ausente, com outro momento, evento, nível, condição
     * ou função, desligado ou só em réplica.
     */
    TRIGGER("trigger"),
    /**
     * Função de um gatilho, ou chamada por uma, ausente, com qualquer parte da definição diferente
     * ou outro dono, ou outra função com o mesmo nome.
     */
    TRIGGER_FUNCTION("trigger_function"),
    /** Regra numa tabela de {@code public}, ou regra além da própria numa visão. */
    RULE("rule"),
    /** Papel da aplicação, ou o que migra, que pode desligar os gatilhos da própria sessão. */
    ROLE("role");

    private final String value;

    Item(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }
  }

  /** Rótulo da regra numa tabela sem gatilho na lista: o nome dela pode ser de quem altera. */
  static final String OTHER_TABLE = "other";

  /** Rótulo do desvio que não é de uma tabela. */
  static final String NO_TABLE = "none";

  /**
   * Um desvio: o item e a tabela da lista fixa, {@code other} numa regra fora dela e {@code none}
   * num papel.
   */
  public record Finding(String table, Item item) {}

  /**
   * O que a conferência leu do banco.
   *
   * @param tablesWithRule tabelas de {@code public} com regra
   * @param replicaRole algum papel conferido pode pôr a sessão em réplica
   */
  record Catalog(
      Set<Trigger> triggers,
      Set<Function> functions,
      Set<String> tablesWithRule,
      boolean replicaRole) {}

  private final DataSource dataSource;
  private final Map<Finding, AtomicInteger> gauges = new HashMap<>();

  public MainTriggerGuard(DataSource dataSource, MeterRegistry registry) {
    this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    for (String table : MainTriggers.TABLES) {
      publish(new Finding(table, Item.TRIGGER), registry);
      publish(new Finding(table, Item.TRIGGER_FUNCTION), registry);
      publish(new Finding(table, Item.RULE), registry);
    }
    publish(new Finding(OTHER_TABLE, Item.RULE), registry);
    publish(new Finding(NO_TABLE, Item.ROLE), registry);
  }

  private void publish(Finding finding, MeterRegistry registry) {
    AtomicInteger value = new AtomicInteger();
    gauges.put(finding, value);
    Gauge.builder(METRIC, value, AtomicInteger::get)
        .description("Main database triggers unlike the migrated definition")
        .tags(Tags.of("table", finding.table(), "item", finding.item().value()))
        .strongReference(true)
        .register(registry);
  }

  /**
   * Confere os gatilhos, as funções, as regras e os papéis, publica o resultado e devolve os
   * desvios, por tabela e item. Se a leitura do catálogo falha, o resultado publicado antes fica
   * como está.
   */
  public List<Finding> verify() throws SQLException {
    Catalog catalog;
    try (Connection connection = dataSource.getConnection()) {
      catalog =
          new Catalog(
              triggers(connection),
              functions(connection),
              tablesWithRule(connection),
              replicaRole(connection));
    }
    List<Finding> findings = compare(catalog);
    publish(findings);
    return findings;
  }

  /** Os desvios entre o que o catálogo tem e a lista fixa. */
  static List<Finding> compare(Catalog catalog) {
    Set<Finding> findings = new HashSet<>();
    for (Trigger found : catalog.triggers()) {
      if (!MainTriggers.TRIGGERS.contains(found)) {
        findings.add(new Finding(found.table(), Item.TRIGGER));
      }
    }
    Set<String> changed = changedNames(catalog.functions());
    for (Trigger expected : MainTriggers.TRIGGERS) {
      if (!catalog.triggers().contains(expected)) {
        findings.add(new Finding(expected.table(), Item.TRIGGER));
      }
      if (!Collections.disjoint(changed, MainTriggers.executedBy(expected))) {
        findings.add(new Finding(expected.table(), Item.TRIGGER_FUNCTION));
      }
    }
    for (String table : catalog.tablesWithRule()) {
      String label = MainTriggers.TABLES.contains(table) ? table : OTHER_TABLE;
      findings.add(new Finding(label, Item.RULE));
    }
    if (catalog.replicaRole()) {
      findings.add(new Finding(NO_TABLE, Item.ROLE));
    }
    return findings.stream()
        .sorted(Comparator.comparing(Finding::table).thenComparing(Finding::item))
        .toList();
  }

  /** Os nomes da lista em que as funções do banco não são exatamente as esperadas. */
  private static Set<String> changedNames(Set<Function> functions) {
    Map<String, Set<Function>> expected = byName(MainTriggers.FUNCTIONS);
    Map<String, Set<Function>> found = byName(functions);
    return expected.keySet().stream()
        .filter(name -> !expected.get(name).equals(found.get(name)))
        .collect(Collectors.toSet());
  }

  private static Map<String, Set<Function>> byName(Set<Function> functions) {
    return functions.stream().collect(Collectors.groupingBy(Function::name, Collectors.toSet()));
  }

  private void publish(List<Finding> findings) {
    gauges.forEach((finding, value) -> value.set(findings.contains(finding) ? 1 : 0));
    for (Finding finding : findings) {
      LOG.atError()
          .addKeyValue("alert", ALERT)
          .addKeyValue("table", finding.table())
          .addKeyValue("item", finding.item().value())
          .log("{}: table {} fails {}", ALERT, finding.table(), finding.item().value());
    }
  }

  /** Os gatilhos que não são internos do sistema nas tabelas da lista. */
  private static Set<Trigger> triggers(Connection connection) throws SQLException {
    Set<Trigger> triggers = new HashSet<>();
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT c.relname, t.tgname, t.tgtype, t.tgenabled, t.tgdeferrable, t.tginitdeferred,"
                + " t.tgconstraint, t.tgqual IS NOT NULL, t.tgnargs,"
                + " pg_catalog.array_length(t.tgattr::pg_catalog.int2[], 1),"
                + " f.nspname, p.proname, pg_catalog.pg_get_function_identity_arguments(p.oid)"
                + " FROM pg_catalog.pg_trigger t"
                + " JOIN pg_catalog.pg_class c ON c.oid OPERATOR(pg_catalog.=) t.tgrelid"
                + " JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace"
                + " JOIN pg_catalog.pg_proc p ON p.oid OPERATOR(pg_catalog.=) t.tgfoid"
                + " JOIN pg_catalog.pg_namespace f ON f.oid OPERATOR(pg_catalog.=) p.pronamespace"
                + " WHERE NOT t.tgisinternal"
                + " AND n.nspname OPERATOR(pg_catalog.=) 'public'::pg_catalog.name"
                + " AND c.relname::pg_catalog.text OPERATOR(pg_catalog.=) ANY (?)")) {
      try (ResultSet result = query(connection, statement, MainTriggers.TABLES)) {
        while (result.next()) {
          triggers.add(
              new Trigger(
                  result.getString(1),
                  result.getString(2),
                  firing(
                      result.getInt(3),
                      result.getLong(7) != 0,
                      result.getBoolean(5),
                      result.getBoolean(6),
                      result.getBoolean(8) || result.getInt(9) != 0 || result.getInt(10) != 0),
                  result.getString(11)
                      + "."
                      + result.getString(12)
                      + "("
                      + result.getString(13)
                      + ")",
                  result.getString(4)));
        }
      }
    }
    return triggers;
  }

  /** O disparo como a lista fixa o escreve, a partir dos bits do {@code tgtype}. */
  static String firing(
      int type,
      boolean constraint,
      boolean deferrable,
      boolean initiallyDeferred,
      boolean conditional) {
    StringBuilder text = new StringBuilder(constraint ? "CONSTRAINT " : "");
    text.append((type & 2) != 0 ? "BEFORE" : (type & 64) != 0 ? "INSTEAD OF" : "AFTER");
    text.append((type & 1) != 0 ? " ROW" : " STATEMENT");
    text.append((type & 4) != 0 ? " INSERT" : "");
    text.append((type & 8) != 0 ? " DELETE" : "");
    text.append((type & 16) != 0 ? " UPDATE" : "");
    text.append((type & 32) != 0 ? " TRUNCATE" : "");
    text.append(deferrable ? " DEFERRABLE" : "");
    text.append(initiallyDeferred ? " INITIALLY DEFERRED" : "");
    text.append(conditional ? " CONDITIONAL" : "");
    return text.toString();
  }

  /**
   * As funções de {@code public} com o nome de uma da lista, com quaisquer argumentos: uma segunda
   * com o mesmo nome poderia receber a chamada no lugar da primeira. A de agregação, que não tem
   * definição a mostrar, fica com ela vazia e não faz a consulta falhar.
   */
  private static Set<Function> functions(Connection connection) throws SQLException {
    Set<Function> functions = new HashSet<>();
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT p.proname, pg_catalog.oidvectortypes(p.proargtypes),"
                + " CASE WHEN p.prokind OPERATOR(pg_catalog.=) 'a'::pg_catalog.\"char\" THEN NULL"
                + " ELSE pg_catalog.pg_get_functiondef(p.oid) END,"
                + " p.prosecdef, p.proconfig, pg_catalog.pg_get_userbyid(p.proowner)"
                + " FROM pg_catalog.pg_proc p"
                + " JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) p.pronamespace"
                + " WHERE n.nspname OPERATOR(pg_catalog.=) 'public'::pg_catalog.name"
                + " AND p.proname::pg_catalog.text OPERATOR(pg_catalog.=) ANY (?)")) {
      Set<String> names =
          MainTriggers.FUNCTIONS.stream()
              .map(Function::name)
              .collect(Collectors.toCollection(TreeSet::new));
      try (ResultSet result = query(connection, statement, names)) {
        while (result.next()) {
          functions.add(
              new Function(
                  result.getString(1) + "(" + result.getString(2) + ")",
                  sha256(result.getString(3)),
                  result.getBoolean(4),
                  strings(result.getArray(5)),
                  result.getString(6)));
        }
      }
    }
    return functions;
  }

  /**
   * As tabelas de {@code public}, de qualquer tipo, com regra. A que faz de uma visão uma visão
   * ({@code _RETURN}) não conta; com esse nome numa tabela, conta.
   */
  private static Set<String> tablesWithRule(Connection connection) throws SQLException {
    Set<String> tables = new TreeSet<>();
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT c.relname, c.relkind, r.rulename"
                + " FROM pg_catalog.pg_rewrite r"
                + " JOIN pg_catalog.pg_class c ON c.oid OPERATOR(pg_catalog.=) r.ev_class"
                + " JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace"
                + " WHERE n.nspname OPERATOR(pg_catalog.=) 'public'::pg_catalog.name")) {
      try (ResultSet result = execute(statement)) {
        while (result.next()) {
          boolean view = VIEW_KINDS.contains(result.getString(2));
          if (!view || !result.getString(3).equals("_RETURN")) {
            tables.add(result.getString(1));
          }
        }
      }
    }
    return tables;
  }

  /**
   * Algum papel da aplicação, o dono do banco ou um membro direto do dono das tabelas, que é quem
   * aplica as migrações, é superusuário ou tem privilégio no {@code session_replication_role}.
   * {@code has_parameter_privilege} resolve o privilégio dado a {@code PUBLIC} e o herdado, em
   * qualquer salto. Ela não vê o da filiação sem herança, a que o papel chega com {@code SET ROLE},
   * e por isso é perguntada de cada papel de que ele é membro. {@code ALTER SYSTEM} conta como
   * {@code SET}: muda o padrão do parâmetro para toda sessão.
   */
  private static boolean replicaRole(Connection connection) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_roles s WHERE s.rolsuper"
                + " AND pg_catalog.pg_has_role(r.oid, s.oid, 'MEMBER')),"
                + " EXISTS (SELECT 1 FROM pg_catalog.pg_roles s"
                + " WHERE pg_catalog.pg_has_role(r.oid, s.oid, 'MEMBER')"
                + " AND (pg_catalog.has_parameter_privilege("
                + "s.oid, 'session_replication_role', 'SET')"
                + " OR pg_catalog.has_parameter_privilege("
                + "s.oid, 'session_replication_role', 'ALTER SYSTEM')))"
                + " FROM pg_catalog.pg_roles r"
                + " WHERE r.rolname::pg_catalog.text OPERATOR(pg_catalog.=) ANY (?)"
                + " OR EXISTS (SELECT 1 FROM pg_catalog.pg_database d"
                + " WHERE d.datdba OPERATOR(pg_catalog.=) r.oid"
                + " AND d.datname OPERATOR(pg_catalog.=) pg_catalog.current_database())"
                + " OR EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members m"
                + " JOIN pg_catalog.pg_roles o ON o.oid OPERATOR(pg_catalog.=) m.roleid"
                + " WHERE m.member OPERATOR(pg_catalog.=) r.oid"
                + " AND o.rolname OPERATOR(pg_catalog.=) 'app_migrator'::pg_catalog.name)")) {
      boolean found = false;
      try (ResultSet result =
          query(connection, statement, ExpectedRoleMemberships.all().keySet())) {
        while (result.next()) {
          found |= result.getBoolean(1) || result.getBoolean(2);
        }
      }
      return found;
    }
  }

  private static ResultSet query(
      Connection connection, PreparedStatement statement, Set<String> names) throws SQLException {
    statement.setArray(1, connection.createArrayOf("text", names.toArray(String[]::new)));
    return execute(statement);
  }

  private static ResultSet execute(PreparedStatement statement) throws SQLException {
    statement.setQueryTimeout(Math.toIntExact(QUERY_TIMEOUT.toSeconds()));
    return statement.executeQuery();
  }

  private static List<String> strings(@Nullable Array array) throws SQLException {
    return array != null && array.getArray() instanceof String[] texts ? List.of(texts) : List.of();
  }

  private static String sha256(@Nullable String text) {
    if (text == null) {
      return "";
    }
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  @Override
  public String toString() {
    return "MainTriggerGuard";
  }
}
