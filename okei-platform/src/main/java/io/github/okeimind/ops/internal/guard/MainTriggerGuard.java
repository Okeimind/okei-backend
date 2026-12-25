package io.github.okeimind.ops.internal.guard;

import io.github.okeimind.ops.internal.guard.MainTriggers.Function;
import io.github.okeimind.ops.internal.guard.MainTriggers.Trigger;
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
 * estrangeiras): um a mais, um a menos ou um diferente é desvio. De cada função, confere o corpo
 * pelo SHA-256, o {@code SECURITY}, os ajustes e o dono.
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

  private static final Logger LOG = LoggerFactory.getLogger(MainTriggerGuard.class);

  /** O que está diferente do esperado. */
  public enum Item {
    /**
     * Gatilho a mais na tabela, ou um da lista ausente, com outro momento, evento, nível, condição
     * ou função, desligado ou só em réplica.
     */
    TRIGGER("trigger"),
    /** Função de um gatilho ausente, com outro corpo, {@code SECURITY}, ajuste ou dono. */
    TRIGGER_FUNCTION("trigger_function");

    private final String value;

    Item(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }
  }

  /** Um desvio: a tabela da lista fixa e o item. */
  public record Finding(String table, Item item) {}

  private final DataSource dataSource;
  private final Map<Finding, AtomicInteger> gauges = new HashMap<>();

  public MainTriggerGuard(DataSource dataSource, MeterRegistry registry) {
    this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    for (String table : MainTriggers.TABLES) {
      for (Item item : Item.values()) {
        AtomicInteger value = new AtomicInteger();
        gauges.put(new Finding(table, item), value);
        Gauge.builder(METRIC, value, AtomicInteger::get)
            .description("Main database triggers unlike the migrated definition")
            .tags(Tags.of("table", table, "item", item.value()))
            .strongReference(true)
            .register(registry);
      }
    }
  }

  /**
   * Confere os gatilhos e as funções, publica o resultado e devolve os desvios, por tabela e item.
   * Se a leitura do catálogo falha, o resultado publicado antes fica como está.
   */
  public List<Finding> verify() throws SQLException {
    Set<Trigger> triggers;
    Set<Function> functions;
    try (Connection connection = dataSource.getConnection()) {
      triggers = triggers(connection);
      functions = functions(connection);
    }
    List<Finding> findings = compare(triggers, functions);
    publish(findings);
    return findings;
  }

  /** Os desvios entre o que o catálogo tem e a lista fixa. */
  static List<Finding> compare(Set<Trigger> triggers, Set<Function> functions) {
    Set<Finding> findings = new HashSet<>();
    for (Trigger found : triggers) {
      if (!MainTriggers.TRIGGERS.contains(found)) {
        findings.add(new Finding(found.table(), Item.TRIGGER));
      }
    }
    Set<String> changed =
        MainTriggers.FUNCTIONS.stream()
            .filter(function -> !functions.contains(function))
            .map(function -> MainTriggers.signature(function.name()))
            .collect(Collectors.toSet());
    for (Trigger expected : MainTriggers.TRIGGERS) {
      if (!triggers.contains(expected)) {
        findings.add(new Finding(expected.table(), Item.TRIGGER));
      }
      if (changed.contains(expected.function())) {
        findings.add(new Finding(expected.table(), Item.TRIGGER_FUNCTION));
      }
    }
    return findings.stream()
        .sorted(Comparator.comparing(Finding::table).thenComparing(Finding::item))
        .toList();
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

  /** As funções de {@code public} sem argumentos com o nome de uma função da lista. */
  private static Set<Function> functions(Connection connection) throws SQLException {
    Set<Function> functions = new HashSet<>();
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT p.proname, p.prosrc, p.prosecdef, p.proconfig,"
                + " pg_catalog.pg_get_userbyid(p.proowner)"
                + " FROM pg_catalog.pg_proc p"
                + " JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) p.pronamespace"
                + " WHERE p.pronargs OPERATOR(pg_catalog.=) 0::pg_catalog.int2"
                + " AND n.nspname OPERATOR(pg_catalog.=) 'public'::pg_catalog.name"
                + " AND p.proname::pg_catalog.text OPERATOR(pg_catalog.=) ANY (?)")) {
      Set<String> names =
          MainTriggers.FUNCTIONS.stream()
              .map(Function::name)
              .collect(Collectors.toCollection(TreeSet::new));
      try (ResultSet result = query(connection, statement, names)) {
        while (result.next()) {
          functions.add(
              new Function(
                  result.getString(1),
                  sha256(result.getString(2)),
                  result.getBoolean(3),
                  strings(result.getArray(4)),
                  result.getString(5)));
        }
      }
    }
    return functions;
  }

  private static ResultSet query(
      Connection connection, PreparedStatement statement, Set<String> names) throws SQLException {
    statement.setQueryTimeout(Math.toIntExact(QUERY_TIMEOUT.toSeconds()));
    statement.setArray(1, connection.createArrayOf("text", names.toArray(String[]::new)));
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
