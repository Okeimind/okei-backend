package io.github.okeimind.tenancy;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.UuidV7Generator;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Apoio dos testes de contexto de tenant: a tabela-isca, os repositórios-isca e a subida de uma
 * aplicação Spring com a configuração automática real, conectada com um papel de runtime.
 */
final class TenantFixtureApplications {

  static final String PRODUCTION = "production";
  static final String SANDBOX = "sandbox";

  /** Relógio fixo das aplicações de teste; nenhuma asserção depende dele. */
  static final Clock CLOCK = Clock.fixed(Instant.parse("2026-03-02T12:00:00Z"), ZoneOffset.UTC);

  private TenantFixtureApplications() {}

  /** Cria a tabela-isca {@code rls_test.tenant_bait}, no padrão de tabela de tenant. */
  static void createBaitTable(MigratedPostgres database) throws SQLException, IOException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(resource("/db/tenant_bait.sql"));
    }
  }

  /** Grava uma linha da isca como administrador, que ignora a RLS. */
  static void insertBait(
      MigratedPostgres database,
      UUID organizationId,
      UUID accountId,
      String environment,
      String label)
      throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO rls_test.tenant_bait"
                    + " (id, organization_id, account_id, environment, label)"
                    + " VALUES (?, ?, ?, ?, ?)")) {
      statement.setObject(1, UUID.randomUUID());
      statement.setObject(2, organizationId);
      statement.setObject(3, accountId);
      statement.setString(4, environment);
      statement.setString(5, label);
      statement.executeUpdate();
    }
  }

  /** Sobe a aplicação com o papel e o tamanho de pool pedidos. */
  static ConfigurableApplicationContext start(
      Class<?> application,
      PostgreSQLContainer postgres,
      MigratedPostgres database,
      String role,
      int poolSize,
      String... extraArguments)
      throws SQLException {
    List<String> arguments = new ArrayList<>();
    arguments.add("--spring.autoconfigure.exclude=");
    arguments.add("--spring.flyway.enabled=false");
    arguments.add("--spring.datasource.url=" + postgres.getJdbcUrl());
    arguments.add("--spring.datasource.username=" + role);
    arguments.add("--spring.datasource.password=" + database.passwordOf(role));
    arguments.add("--spring.datasource.hikari.maximum-pool-size=" + poolSize);
    arguments.add("--spring.datasource.hikari.minimum-idle=" + poolSize);
    arguments.addAll(List.of(extraArguments));
    return new SpringApplicationBuilder(application)
        .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .web(WebApplicationType.NONE)
        .bannerMode(Banner.Mode.OFF)
        .run(arguments.toArray(String[]::new));
  }

  static Clock clock() {
    return CLOCK;
  }

  static UuidV7Generator uuidV7Generator() {
    return new UuidV7Generator(CLOCK);
  }

  private static String resource(String path) throws IOException {
    try (InputStream in = TenantFixtureApplications.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("Recurso de teste ausente: " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /**
   * Repositório-isca da tabela {@code rls_test.tenant_bait}. Conta as vezes que o corpo dos métodos
   * roda, para o teste ver que o interceptor recusou antes de qualquer SQL. O contador é estático:
   * método estático não passa pelo proxy.
   */
  public static class BaitRepository implements TenantScoped {

    private static final AtomicInteger BODY_CALLS = new AtomicInteger();

    private final JdbcTemplate jdbc;

    public BaitRepository(DataSource dataSource) {
      this.jdbc = new JdbcTemplate(dataSource);
    }

    public List<String> labels() {
      BODY_CALLS.incrementAndGet();
      return jdbc.queryForList(
          "SELECT label FROM rls_test.tenant_bait ORDER BY label", String.class);
    }

    /** Linhas visíveis por conta. */
    public Map<UUID, Integer> countByAccount() {
      BODY_CALLS.incrementAndGet();
      Map<UUID, Integer> counts = new HashMap<>();
      jdbc.query(
          "SELECT account_id, count(*) FROM rls_test.tenant_bait GROUP BY account_id",
          (java.sql.ResultSet row) -> {
            counts.put(row.getObject(1, UUID.class), row.getInt(2));
          });
      return counts;
    }

    public void insert(UUID organizationId, UUID accountId, String environment, String label) {
      BODY_CALLS.incrementAndGet();
      jdbc.update(
          "INSERT INTO rls_test.tenant_bait (id, organization_id, account_id, environment, label)"
              + " VALUES (?, ?, ?, ?, ?)",
          UUID.randomUUID(),
          organizationId,
          accountId,
          environment,
          label);
    }

    /** Método sem SQL marcado como de bootstrap: o interceptor não o confere. */
    @TenantScoped.Bootstrap
    public String bootstrapProbe() {
      return "bootstrap";
    }

    public static int bodyCalls() {
      return BODY_CALLS.get();
    }
  }

  /**
   * Repositório-isca que grava variáveis {@code app.*} na sessão, fora da função de contexto: o
   * escopo com {@code SET} sem {@code LOCAL} e o resto com {@code set_config(..., false)},
   * inclusive a marca da transação em que roda.
   */
  public static class SessionWriterRepository implements TenantScoped {

    private final JdbcTemplate jdbc;

    public SessionWriterRepository(DataSource dataSource) {
      this.jdbc = new JdbcTemplate(dataSource);
    }

    public void writeOrgScopeInTheSession(String environment, UUID organizationId) {
      jdbc.execute("SET app.scope = 'org'");
      jdbc.execute("SET SESSION app.account_id = ''");
      jdbc.queryForObject("SELECT set_config('app.env', ?, false)", String.class, environment);
      jdbc.queryForObject(
          "SELECT set_config('app.org_id', ?, false)", String.class, organizationId.toString());
      jdbc.queryForObject(
          "SELECT set_config('app.xact_id', pg_current_xact_id()::text, false)", String.class);
    }
  }

  /**
   * Repositório-isca com transação própria por anotação: o SQL roda numa transação nova ou fora de
   * transação, e não na transação de quem chama. Usa o contador do {@link BaitRepository}.
   */
  public static class SelfTransactionalRepository implements TenantScoped {

    private final JdbcTemplate jdbc;

    public SelfTransactionalRepository(DataSource dataSource) {
      this.jdbc = new JdbcTemplate(dataSource);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<String> labelsInANewTransaction() {
      BaitRepository.BODY_CALLS.incrementAndGet();
      return jdbc.queryForList(
          "SELECT label FROM rls_test.tenant_bait ORDER BY label", String.class);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<String> labelsWithoutATransaction() {
      BaitRepository.BODY_CALLS.incrementAndGet();
      return jdbc.queryForList(
          "SELECT label FROM rls_test.tenant_bait ORDER BY label", String.class);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void insertInANewTransaction(
        UUID organizationId, UUID accountId, String environment, String label) {
      BaitRepository.BODY_CALLS.incrementAndGet();
      jdbc.update(
          "INSERT INTO rls_test.tenant_bait (id, organization_id, account_id, environment, label)"
              + " VALUES (?, ?, ?, ?, ?)",
          UUID.randomUUID(),
          organizationId,
          accountId,
          environment,
          label);
    }

    @Transactional
    public List<String> labelsInTheCallerTransaction() {
      BaitRepository.BODY_CALLS.incrementAndGet();
      return jdbc.queryForList(
          "SELECT label FROM rls_test.tenant_bait ORDER BY label", String.class);
    }
  }

  /**
   * Resultado de uma tentativa de ler a isca: a lista lida ou a exceção do contexto. O teste exige
   * a exceção nos ganchos depois do commit, e nunca a lista vazia.
   */
  static Object attempt(Supplier<List<String>> read) {
    try {
      return read.get();
    } catch (TenantContextException error) {
      return error;
    }
  }

  /** Evento publicado na transação; o listener grava o resultado da leitura em {@code outcome}. */
  public record AfterCommitEvent(AtomicReference<Object> outcome) {}

  public record AfterRollbackEvent(AtomicReference<Object> outcome) {}

  public record BeforeCommitEvent(AtomicReference<Object> outcome) {}

  /** Evento que roda uma ação no listener {@code AFTER_COMMIT} de ordem padrão. */
  public record AfterCommitAction(Runnable action) {}

  /**
   * Listeners de evento transacional ordenados antes de tudo, inclusive da marca do contexto, que
   * lêem a isca pelo repositório de tenant.
   */
  public static class TransactionalListeners {

    private final BaitRepository bait;

    public TransactionalListeners(BaitRepository bait) {
      this.bait = bait;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void afterCommit(AfterCommitEvent event) {
      event.outcome().set(attempt(bait::labels));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_ROLLBACK)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void afterRollback(AfterRollbackEvent event) {
      event.outcome().set(attempt(bait::labels));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void afterCommitAction(AfterCommitAction event) {
      event.action().run();
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void beforeCommit(BeforeCommitEvent event) {
      event.outcome().set(attempt(bait::labels));
    }
  }

  /** Serviço comum, sem tenant, que abre a própria transação por anotação. */
  public static class NewTransactionService {

    private final JdbcTemplate jdbc;

    public NewTransactionService(DataSource dataSource) {
      this.jdbc = new JdbcTemplate(dataSource);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void touch() {
      jdbc.queryForObject("SELECT 1", Integer.class);
    }
  }
}
