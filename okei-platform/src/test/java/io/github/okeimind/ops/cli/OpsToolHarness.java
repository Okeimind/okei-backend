package io.github.okeimind.ops.cli;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TestEnvironments;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * A ferramenta de operação de verdade ({@link OpsTool}) contra o PostgreSQL de teste com as
 * migrações reais, conectada como {@code app_ops}, fora do modo local, com o relógio simulado. O
 * teste grava e confere como administrador, que ignora a RLS.
 */
public final class OpsToolHarness {

  /** Instante inicial do relógio simulado, com microssegundos. */
  public static final Instant START = Instant.parse("2026-12-14T09:30:00.123456Z");

  /** Relógio simulado compartilhado pelos contextos da ferramenta deste teste. */
  public static final MutableClock CLOCK = new MutableClock(START, ZoneOffset.UTC);

  /** Saída de uma execução. */
  public record Run(int exit, String out, String err) {

    public List<String> outLines() {
      return out.isEmpty() ? List.of() : List.of(out.split("\n"));
    }

    /** Valor da linha {@code <rótulo>: <valor>} da saída padrão. */
    public String value(String label) {
      return outLines().stream()
          .filter(line -> line.startsWith(label + ": "))
          .map(line -> line.substring(label.length() + 2))
          .findFirst()
          .orElseThrow(() -> new AssertionError("no line " + label + " in the output"));
    }

    public UUID id(String label) {
      return UUID.fromString(value(label));
    }
  }

  /** Relógio do contexto da ferramenta: o simulado, no lugar do relógio do sistema. */
  static final class ClockConfiguration {
    @Bean
    @Primary
    MutableClock testClock() {
      return CLOCK;
    }
  }

  private final MigratedPostgres database;
  private final Map<String, Object> extraProperties;

  public OpsToolHarness(MigratedPostgres database) {
    this(database, Map.of());
  }

  public OpsToolHarness(MigratedPostgres database, Map<String, Object> extraProperties) {
    this.database = database;
    this.extraProperties = Map.copyOf(extraProperties);
  }

  public MigratedPostgres database() {
    return database;
  }

  /** Ajuste do construtor: banco como {@code app_ops}, fora do modo local, relógio simulado. */
  Consumer<SpringApplicationBuilder> customization() {
    return customization("app_ops");
  }

  Consumer<SpringApplicationBuilder> customization(String role) {
    String password;
    try {
      password = database.passwordOf(role);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    // Fonte de maior precedência, como as variáveis de ambiente da implantação: vence o
    // application-ops.yml, inclusive no usuário do banco.
    Map<String, Object> properties = new java.util.LinkedHashMap<>();
    String[] environment = TestEnvironments.OUTSIDE_LOCAL_MODE.split("=", 2);
    properties.put(environment[0], environment[1]);
    properties.put("spring.datasource.url", database.container().getJdbcUrl());
    properties.put("spring.datasource.username", role);
    properties.put("spring.datasource.password", password);
    properties.put("okei.database.migration-role", database.container().getUsername());
    properties.putAll(extraProperties);
    return builder ->
        builder
            .sources(ClockConfiguration.class)
            .initializers(context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(
                        new org.springframework.core.env.MapPropertySource(
                            "ops-test", properties)));
  }

  /** Roda a ferramenta inteira, do argumento ao código de saída. */
  public Run run(String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int exit;
    try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      exit =
          withoutLoggingSystem(() -> OpsTool.execute(args, outStream, errStream, customization()));
    }
    return new Run(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  /** Roda a ferramenta inteira com um ajuste próprio do construtor, como o do perfil local. */
  public static Run runWith(Consumer<SpringApplicationBuilder> customization, String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int exit;
    try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      exit = withoutLoggingSystem(() -> OpsTool.execute(args, outStream, errStream, customization));
    }
    return new Run(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  /** Sobe o contexto da ferramenta com um ajuste próprio do construtor. */
  public static ConfigurableApplicationContext openWith(
      Consumer<SpringApplicationBuilder> customization) {
    return withoutLoggingSystem(() -> OpsTool.start(customization));
  }

  /** Um contexto da ferramenta aberto, para rodar vários comandos em paralelo. */
  public ConfigurableApplicationContext open() {
    return withoutLoggingSystem(() -> OpsTool.start(customization()));
  }

  /** Roda um comando num contexto aberto, como a ferramenta faria depois de subir. */
  public static Run run(ConfigurableApplicationContext context, String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int exit;
    try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      try {
        exit =
            context
                .getBean(OpsCommands.class)
                .execute(CommandLine.parse(args), outStream, errStream);
      } catch (CommandLine.UsageException e) {
        throw new AssertionError(e);
      }
    }
    return new Run(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  /** Propriedade do Spring Boot que escolhe o sistema de log; {@code none} não reconfigura. */
  private static final String LOGGING_SYSTEM = "org.springframework.boot.logging.LoggingSystem";

  /**
   * Sobe a ferramenta sem o sistema de log do Spring. O perfil {@code ops} reconfiguraria o Logback
   * do JVM inteiro (saída de erro, a partir de WARN), e os contextos dos outros testes no mesmo
   * processo herdariam isso. O log continua passando pelo Logback com a configuração que já está de
   * pé, e a captura de log dos testes o enxerga. O {@code OpsProfileIT} confere a configuração de
   * log do perfil com o sistema de log real.
   */
  static synchronized <T> T withoutLoggingSystem(java.util.function.Supplier<T> start) {
    String previous = System.getProperty(LOGGING_SYSTEM);
    System.setProperty(LOGGING_SYSTEM, "none");
    try {
      return start.get();
    } finally {
      if (previous == null) {
        System.clearProperty(LOGGING_SYSTEM);
      } else {
        System.setProperty(LOGGING_SYSTEM, previous);
      }
    }
  }

  // Leitura e gravação como administrador

  /** Apaga todos os operadores, para um teste começar com a tabela vazia. */
  public void clearOperators() throws SQLException {
    try (Connection admin = database.admin()) {
      admin.createStatement().execute("TRUNCATE public.operator");
    }
  }

  /**
   * Grava um operador como administrador e devolve o id. O primeiro da tabela fica sem criador,
   * como o do {@code --bootstrap}; os seguintes têm o primeiro como criador, porque só um operador
   * pode ficar sem.
   */
  public UUID insertOperator(String name, String status) throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO public.operator (id, display_name, status, created_at, created_by,"
                    + " status_changed_at, status_changed_by)"
                    + " VALUES (?, ?, ?, ?, (SELECT o.id FROM public.operator o"
                    + " WHERE o.created_by IS NULL), ?, ?)")) {
      statement.setObject(1, id);
      statement.setString(2, name);
      statement.setString(3, status);
      statement.setTimestamp(4, Timestamp.from(START));
      boolean inactive = status.equals("inactive");
      statement.setTimestamp(5, inactive ? Timestamp.from(START) : null);
      statement.setObject(6, inactive ? id : null);
      statement.executeUpdate();
    }
    return id;
  }

  /** Linhas de uma consulta do administrador, uma coluna por valor, separadas por {@code |}. */
  public List<String> rows(String sql, Object... parameters) throws SQLException {
    List<String> rows = new ArrayList<>();
    try (Connection admin = database.admin();
        PreparedStatement statement = admin.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        statement.setObject(i + 1, parameters[i]);
      }
      try (ResultSet result = statement.executeQuery()) {
        int columns = result.getMetaData().getColumnCount();
        while (result.next()) {
          List<String> values = new ArrayList<>();
          for (int c = 1; c <= columns; c++) {
            values.add(String.valueOf(result.getObject(c)));
          }
          rows.add(String.join("|", values));
        }
      }
    }
    return rows;
  }

  public long count(String sql, Object... parameters) throws SQLException {
    return Long.parseLong(rows(sql, parameters).getFirst());
  }

  /** Conta da organização, com a cabeça da cadeia da conta, gravadas como administrador. */
  public UUID createAccountWithChain(UUID organization, String environment) throws SQLException {
    UUID account = UUID.randomUUID();
    try (Connection admin = database.admin()) {
      io.github.okeimind.db.TenantFixtures.createAccount(
          admin, account, organization, environment, "Conta de teste", START);
      try (PreparedStatement statement =
          admin.prepareStatement(
              "INSERT INTO public.audit_chain (environment, scope_type, scope_id,"
                  + " organization_id, account_id) VALUES (?, 'account', ?, ?, ?)")) {
        statement.setString(1, environment);
        statement.setObject(2, account);
        statement.setObject(3, organization);
        statement.setObject(4, account);
        statement.executeUpdate();
      }
    }
    return account;
  }

  /**
   * Linhas de uma consulta feita por um papel de runtime real, numa transação com o contexto de
   * tenant aberto pela função do banco.
   */
  public List<String> rowsAs(
      String role,
      String scope,
      String environment,
      UUID organization,
      @org.jspecify.annotations.Nullable UUID account,
      String sql)
      throws SQLException {
    List<String> rows = new ArrayList<>();
    try (Connection connection = database.connectAs(role)) {
      connection.setAutoCommit(false);
      try (PreparedStatement open =
          connection.prepareStatement("SELECT public.open_tenant_context(?, ?, ?, ?)")) {
        open.setString(1, scope);
        open.setString(2, environment);
        open.setObject(3, organization);
        open.setObject(4, account);
        open.execute();
      }
      try (PreparedStatement statement = connection.prepareStatement(sql);
          ResultSet result = statement.executeQuery()) {
        int columns = result.getMetaData().getColumnCount();
        while (result.next()) {
          List<String> values = new ArrayList<>();
          for (int c = 1; c <= columns; c++) {
            values.add(String.valueOf(result.getObject(c)));
          }
          rows.add(String.join("|", values));
        }
      } finally {
        connection.rollback();
      }
    }
    return rows;
  }

  /** Contagens das tabelas que a ferramenta grava, para conferir que nada mudou. */
  public List<Long> footprint() throws SQLException {
    List<Long> counts = new ArrayList<>();
    for (String table :
        List.of("organization", "api_credential", "audit_chain", "audit_event", "operator")) {
      counts.add(count("SELECT count(*) FROM public." + table));
    }
    return counts;
  }
}
