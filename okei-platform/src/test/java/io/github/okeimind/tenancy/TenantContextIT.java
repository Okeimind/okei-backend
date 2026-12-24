package io.github.okeimind.tenancy;

import static io.github.okeimind.tenancy.TenantFixtureApplications.PRODUCTION;
import static io.github.okeimind.tenancy.TenantFixtureApplications.SANDBOX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContextException.Reason;
import io.github.okeimind.tenancy.TenantFixtureApplications.AfterCommitAction;
import io.github.okeimind.tenancy.TenantFixtureApplications.AfterCommitEvent;
import io.github.okeimind.tenancy.TenantFixtureApplications.AfterRollbackEvent;
import io.github.okeimind.tenancy.TenantFixtureApplications.BaitRepository;
import io.github.okeimind.tenancy.TenantFixtureApplications.BeforeCommitEvent;
import io.github.okeimind.tenancy.TenantFixtureApplications.NewTransactionService;
import io.github.okeimind.tenancy.TenantFixtureApplications.SelfTransactionalRepository;
import io.github.okeimind.tenancy.TenantFixtureApplications.SessionWriterRepository;
import io.github.okeimind.tenancy.TenantFixtureApplications.TransactionalListeners;
import io.github.okeimind.tenancy.internal.DeclaredScope;
import io.github.okeimind.tenancy.internal.JdbcTenantContext;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * {@link TenantContext} e o interceptor dos repositórios de tenant sobre o PostgreSQL com as
 * migrações reais, pela aplicação Spring com a configuração automática, conectada como {@code
 * app_api}.
 *
 * <p>Duas barreiras, cada uma com o próprio teste: a do banco (a política devolve zero linhas sem
 * contexto) e a da aplicação (o repositório de tenant falha sem escopo, antes de qualquer SQL). A
 * aplicação {@code single} tem pool de uma conexão, conferida pelo {@code pg_backend_pid()}; a
 * {@code pooled} tem quatro conexões, para a transação interna e para as threads concorrentes.
 */
@Testcontainers
class TenantContextIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static MigratedPostgres database;

  // Dados gerados a cada execução: duas organizações, contas irmãs e uma conta de sandbox.
  private static final UUID ORG_X = UUID.randomUUID();
  private static final UUID ORG_Y = UUID.randomUUID();
  private static final UUID X1 = UUID.randomUUID();
  private static final UUID X2 = UUID.randomUUID();
  private static final UUID X3_SANDBOX = UUID.randomUUID();
  private static final UUID Y1 = UUID.randomUUID();
  private static final UUID Y2 = UUID.randomUUID();

  private static final TenantScope SCOPE_X1 = TenantScope.account(PRODUCTION, ORG_X, X1);
  private static final TenantScope SCOPE_X2 = TenantScope.account(PRODUCTION, ORG_X, X2);
  private static final TenantScope SCOPE_X3_SANDBOX =
      TenantScope.account(SANDBOX, ORG_X, X3_SANDBOX);
  private static final TenantScope SCOPE_Y1 = TenantScope.account(PRODUCTION, ORG_Y, Y1);
  private static final TenantScope SCOPE_Y2 = TenantScope.account(PRODUCTION, ORG_Y, Y2);

  /** Linhas da isca por conta, fixas no teste. */
  private static final Map<UUID, Integer> ROWS_BY_ACCOUNT = Map.of(X1, 2, X2, 1, Y1, 1, Y2, 3);

  private static App single;
  private static App pooled;

  @BeforeAll
  static void start() throws Exception {
    database = MigratedPostgres.migrate(POSTGRES);
    TenantFixtureApplications.createBaitTable(database);
    insertBait(ORG_X, X1, PRODUCTION, "x1-a");
    insertBait(ORG_X, X1, PRODUCTION, "x1-b");
    insertBait(ORG_X, X2, PRODUCTION, "x2");
    insertBait(ORG_X, X3_SANDBOX, SANDBOX, "x3-sandbox");
    insertBait(ORG_Y, Y1, PRODUCTION, "y1");
    insertBait(ORG_Y, Y2, PRODUCTION, "y2-a");
    insertBait(ORG_Y, Y2, PRODUCTION, "y2-b");
    insertBait(ORG_Y, Y2, PRODUCTION, "y2-c");
    single = App.start(1);
    pooled = App.start(4);
  }

  @AfterAll
  static void stop() {
    for (App app : new App[] {single, pooled}) {
      if (app != null) {
        app.context().close();
      }
    }
  }

  @Test
  void currentScopeIsTheDeclaredScopeOpenedInTheTransaction() {
    TenantScope current =
        pooled.tenants().call(SCOPE_X1, status -> pooled.tenants().currentScope());
    assertThat(current).isEqualTo(SCOPE_X1);
    assertThatThrownBy(() -> pooled.tenants().currentScope())
        .isInstanceOfSatisfying(
            TenantContextException.class, e -> assertThat(e.reason()).isEqualTo(Reason.NO_SCOPE));
    assertThatThrownBy(() -> pooled.plain().execute(status -> pooled.tenants().currentScope()))
        .isInstanceOfSatisfying(
            TenantContextException.class, e -> assertThat(e.reason()).isEqualTo(Reason.NO_SCOPE));
  }

  // Barreira do banco e barreira da aplicação

  @Test
  void transactionWithoutScopeSeesNoRowsOfTheBaitTableAndNoError() {
    List<String> single =
        TenantContextIT.single.plain().execute(status -> TenantContextIT.single.rawLabels());
    List<String> pooled =
        TenantContextIT.pooled.plain().execute(status -> TenantContextIT.pooled.rawLabels());

    assertThat(single).isEmpty();
    assertThat(pooled).isEmpty();
  }

  @Test
  void tenantRepositoryWithoutDeclaredScopeFailsBeforeAnySql() {
    int before = BaitRepository.bodyCalls();

    assertRefused(Reason.NO_SCOPE, () -> single.plain().execute(status -> single.bait().labels()));
    assertRefused(Reason.NO_SCOPE, () -> single.bait().labels());
    assertRefused(Reason.NO_SCOPE, () -> single.bait().countByAccount());

    assertThat(BaitRepository.bodyCalls()).isEqualTo(before);
  }

  @Test
  void bootstrapAndObjectMethodsOfATenantRepositoryAreNotChecked() {
    assertThat(single.bait().bootstrapProbe()).isEqualTo("bootstrap");
    assertThat(single.bait().toString()).isNotEmpty();
    assertThat(single.bait().hashCode()).isEqualTo(single.bait().hashCode());
  }

  // Repositório com transação própria: o interceptor confere a transação em que o SQL roda

  @Test
  void tenantRepositoryMethodThatOpensANewTransactionFailsBeforeAnySql() {
    int before = BaitRepository.bodyCalls();

    List<String> outer =
        pooled
            .tenants()
            .call(
                SCOPE_X1,
                status -> {
                  assertRefused(
                      Reason.NOT_OPENED,
                      () -> pooled.selfTransactional().labelsInANewTransaction());
                  assertRefused(
                      Reason.NOT_OPENED,
                      () -> {
                        pooled
                            .selfTransactional()
                            .insertInANewTransaction(ORG_X, X1, PRODUCTION, "x1-new");
                        return null;
                      });
                  return pooled.bait().labels();
                });

    assertThat(BaitRepository.bodyCalls()).isEqualTo(before + 1);
    assertThat(outer).containsExactly("x1-a", "x1-b");
  }

  @Test
  void tenantRepositoryMethodThatRunsWithoutATransactionFailsBeforeAnySql() {
    int before = BaitRepository.bodyCalls();

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status ->
                assertRefused(
                    Reason.NO_TRANSACTION,
                    () -> pooled.selfTransactional().labelsWithoutATransaction()));

    assertThat(BaitRepository.bodyCalls()).isEqualTo(before);
  }

  @Test
  void tenantRepositoryMethodThatJoinsTheCallerTransactionReadsItsScope() {
    List<String> labels =
        pooled
            .tenants()
            .call(SCOPE_X1, status -> pooled.selfTransactional().labelsInTheCallerTransaction());

    assertThat(labels).containsExactly("x1-a", "x1-b");
    assertRefused(Reason.NO_SCOPE, () -> pooled.selfTransactional().labelsInTheCallerTransaction());
  }

  // Ganchos depois do commit: a marca sai antes do commit no banco, e o repositório falha

  @Test
  void transactionalListenerAfterCommitIsRefusedAndNeverReadsAnEmptyList() {
    int before = BaitRepository.bodyCalls();
    AtomicReference<Object> outcome = new AtomicReference<>();

    pooled
        .tenants()
        .run(SCOPE_X1, status -> pooled.context().publishEvent(new AfterCommitEvent(outcome)));

    assertRefusedOutcome(outcome, Reason.NOT_OPENED);
    assertThat(BaitRepository.bodyCalls()).isEqualTo(before);
  }

  @Test
  void transactionalListenerAfterRollbackIsRefusedAndNeverReadsAnEmptyList() {
    int before = BaitRepository.bodyCalls();
    AtomicReference<Object> outcome = new AtomicReference<>();

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status -> {
              pooled.context().publishEvent(new AfterRollbackEvent(outcome));
              status.setRollbackOnly();
            });

    assertRefusedOutcome(outcome, Reason.NOT_OPENED);
    assertThat(BaitRepository.bodyCalls()).isEqualTo(before);
  }

  @Test
  void transactionalListenerBeforeCommitStillReadsInsideTheTransaction() {
    AtomicReference<Object> outcome = new AtomicReference<>();

    pooled
        .tenants()
        .run(SCOPE_X1, status -> pooled.context().publishEvent(new BeforeCommitEvent(outcome)));

    assertThat(outcome.get()).isEqualTo(List.of("x1-a", "x1-b"));
  }

  @Test
  void synchronizationAfterCommitIsRefusedAlsoThroughTheTenantContext() {
    int before = BaitRepository.bodyCalls();
    AtomicReference<Object> repository = new AtomicReference<>();
    AtomicReference<Object> joined = new AtomicReference<>();
    AtomicReference<Object> newTransaction = new AtomicReference<>();
    DefaultTransactionDefinition requiresNew =
        new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status ->
                registerFirst(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        repository.set(TenantFixtureApplications.attempt(pooled.bait()::labels));
                        joined.set(
                            TenantFixtureApplications.attempt(() ->
                                pooled.tenants().call(SCOPE_X1, inside -> pooled.bait().labels())));
                        newTransaction.set(
                            TenantFixtureApplications.attempt(() ->
                                pooled
                                    .tenants()
                                    .call(
                                        SCOPE_X1, requiresNew, inside -> pooled.bait().labels())));
                      }
                    }));

    assertRefusedOutcome(repository, Reason.NOT_OPENED);
    assertRefusedOutcome(joined, Reason.NOT_OPENED);
    // O caminho certo depois do commit: uma transação nova aberta pelo TenantContext.
    assertThat(newTransaction.get()).isEqualTo(List.of("x1-a", "x1-b"));
    assertThat(BaitRepository.bodyCalls()).isEqualTo(before + 1);
  }

  @Test
  void synchronizationAfterCompletionIsRefusedAndNeverReadsAnEmptyList() {
    int before = BaitRepository.bodyCalls();
    AtomicReference<Object> afterCommit = new AtomicReference<>();
    AtomicReference<Object> afterRollback = new AtomicReference<>();

    pooled.tenants().run(SCOPE_X1, status -> registerFirst(completionProbe(afterCommit)));
    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status -> {
              registerFirst(completionProbe(afterRollback));
              status.setRollbackOnly();
            });

    assertRefusedOutcome(afterCommit, Reason.NOT_OPENED);
    assertRefusedOutcome(afterRollback, Reason.NOT_OPENED);
    assertThat(BaitRepository.bodyCalls()).isEqualTo(before);
  }

  // Transação nova dentro de um gancho depois do commit: a marca não volta

  @ParameterizedTest(name = "ordem {0}")
  @ValueSource(ints = {Ordered.HIGHEST_PRECEDENCE, Ordered.LOWEST_PRECEDENCE})
  void newTransactionOfTheTenantContextInsideAfterCommitDoesNotBringTheMarkBack(int order) {
    int before = BaitRepository.bodyCalls();
    AtomicReference<Object> newTransaction = new AtomicReference<>();
    AtomicReference<Object> repositoryAfter = new AtomicReference<>();
    AtomicReference<Object> joinedAfter = new AtomicReference<>();
    DefaultTransactionDefinition requiresNew =
        new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status ->
                register(
                    order,
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        newTransaction.set(
                            TenantFixtureApplications.attempt(() ->
                                pooled
                                    .tenants()
                                    .call(
                                        SCOPE_X1, requiresNew, inside -> pooled.bait().labels())));
                        repositoryAfter.set(
                            TenantFixtureApplications.attempt(pooled.bait()::labels));
                        joinedAfter.set(
                            TenantFixtureApplications.attempt(() ->
                                pooled.tenants().call(SCOPE_X1, inside -> pooled.bait().labels())));
                      }
                    }));

    assertThat(newTransaction.get()).isEqualTo(List.of("x1-a", "x1-b"));
    assertRefusedOutcome(repositoryAfter, Reason.NOT_OPENED);
    assertRefusedOutcome(joinedAfter, Reason.NOT_OPENED);
    assertThat(BaitRepository.bodyCalls()).isEqualTo(before + 1);
  }

  @ParameterizedTest(name = "ordem {0}")
  @ValueSource(ints = {Ordered.HIGHEST_PRECEDENCE, Ordered.LOWEST_PRECEDENCE})
  void annotatedNewTransactionInsideAfterCommitDoesNotBringTheMarkBack(int order) {
    int before = BaitRepository.bodyCalls();
    AtomicReference<Object> repositoryAfter = new AtomicReference<>();

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status ->
                register(
                    order,
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        pooled.newTransactions().touch();
                        repositoryAfter.set(
                            TenantFixtureApplications.attempt(pooled.bait()::labels));
                      }
                    }));

    assertRefusedOutcome(repositoryAfter, Reason.NOT_OPENED);
    assertThat(BaitRepository.bodyCalls()).isEqualTo(before);
  }

  /**
   * Um gancho abre uma transação nova; os ganchos seguintes da mesma transação, uma sincronização
   * de ordem padrão e um listener de evento com ordem à frente da marca, continuam sem marca.
   */
  @Test
  void laterHooksAfterANewTransactionInAfterCommitAreRefused() {
    int before = BaitRepository.bodyCalls();
    AtomicReference<Object> laterSynchronization = new AtomicReference<>();
    AtomicReference<Object> listener = new AtomicReference<>();

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status -> {
              pooled.context().publishEvent(new AfterCommitEvent(listener));
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                      pooled.newTransactions().touch();
                    }
                  });
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                      laterSynchronization.set(
                          TenantFixtureApplications.attempt(pooled.bait()::labels));
                    }
                  });
            });

    assertRefusedOutcome(laterSynchronization, Reason.NOT_OPENED);
    assertRefusedOutcome(listener, Reason.NOT_OPENED);
    assertThat(BaitRepository.bodyCalls()).isEqualTo(before);
  }

  /** Antes do commit a transação não terminou: a marca volta depois da transação nova. */
  @Test
  void newTransactionInsideBeforeCommitKeepsTheMarkOfTheTransaction() {
    AtomicReference<Object> afterAnnotated = new AtomicReference<>();
    AtomicReference<Object> afterTenantContext = new AtomicReference<>();
    DefaultTransactionDefinition requiresNew =
        new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status ->
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void beforeCommit(boolean readOnly) {
                        pooled.newTransactions().touch();
                        afterAnnotated.set(
                            TenantFixtureApplications.attempt(pooled.bait()::labels));
                        pooled
                            .tenants()
                            .call(SCOPE_Y1, requiresNew, inside -> pooled.bait().labels());
                        afterTenantContext.set(
                            TenantFixtureApplications.attempt(pooled.bait()::labels));
                      }
                    }));

    assertThat(afterAnnotated.get()).isEqualTo(List.of("x1-a", "x1-b"));
    assertThat(afterTenantContext.get()).isEqualTo(List.of("x1-a", "x1-b"));
  }

  // Transação que já terminou, depois de uma transação nova no afterCompletion

  static Stream<Arguments> scopesAfterTheEnd() {
    return Stream.of(
        Arguments.of("mesmo escopo", SCOPE_X1), Arguments.of("outro tenant", SCOPE_Y1));
  }

  /**
   * Depois de uma transação nova dentro do afterCompletion, o Spring já não vê a transação que
   * terminou como ativa, mas a conexão dela segue ligada. O TenantContext não abre contexto nela, e
   * o SQL direto do gancho seguinte, sem e com transação, continua sem contexto.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("scopesAfterTheEnd")
  void tenantContextDoesNotOpenAContextInTheFinishedTransactionAfterANewOne(
      String description, TenantScope other) {
    AtomicReference<Object> joined = new AtomicReference<>();
    AtomicReference<Object> nextHookRaw = new AtomicReference<>();
    AtomicReference<Object> nextHookPlain = new AtomicReference<>();

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status -> {
              afterCompletion(() -> {
                pooled.newTransactions().touch();
                joined.set(
                    outcomeOf(() -> pooled.tenants().call(other, inside -> pooled.rawLabels())));
              });
              afterCompletion(() -> {
                nextHookRaw.set(outcomeOf(pooled::rawLabels));
                nextHookPlain.set(
                    outcomeOf(() -> pooled.plain().execute(inside -> pooled.rawLabels())));
              });
            });

    assertRefusedOutcome(joined, Reason.NOT_OPENED);
    assertThat(nextHookRaw.get()).isEqualTo(List.of());
    assertThat(nextHookPlain.get()).isEqualTo(List.of());
  }

  @Test
  void writeInTheFinishedTransactionIsRefusedEvenWithExceptionOrRollbackOnly() throws SQLException {
    AtomicReference<Object> withException = new AtomicReference<>();
    AtomicReference<Object> withRollbackOnly = new AtomicReference<>();

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status ->
                afterCompletion(() -> {
                  pooled
                      .tenants()
                      .call(SCOPE_Y1, newTransaction(), inside -> pooled.bait().labels());
                  withException.set(
                      outcomeOf(() ->
                          pooled
                              .tenants()
                              .call(
                                  SCOPE_X1,
                                  inside -> {
                                    insertRaw("after-end-exception");
                                    throw new IllegalStateException("failure after the write");
                                  })));
                  withRollbackOnly.set(
                      outcomeOf(() ->
                          pooled
                              .tenants()
                              .call(
                                  SCOPE_X1,
                                  inside -> {
                                    insertRaw("after-end-rollback-only");
                                    inside.setRollbackOnly();
                                    return null;
                                  })));
                }));

    assertRefusedOutcome(withException, Reason.NOT_OPENED);
    assertRefusedOutcome(withRollbackOnly, Reason.NOT_OPENED);
    assertThat(countAsAdmin("after-end-%")).isZero();
  }

  @Test
  void afterCommitListenerWithANewTransactionCannotOpenAnotherTenantInTheFinishedOne() {
    AtomicReference<Object> joined = new AtomicReference<>();
    AtomicReference<Object> nextHookRaw = new AtomicReference<>();

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status -> {
              pooled
                  .context()
                  .publishEvent(
                      new AfterCommitAction(() -> {
                        pooled.newTransactions().touch();
                        joined.set(
                            outcomeOf(() ->
                                pooled.tenants().call(SCOPE_Y1, inside -> pooled.rawLabels())));
                      }));
              afterCompletion(() -> nextHookRaw.set(outcomeOf(pooled::rawLabels)));
            });

    assertRefusedOutcome(joined, Reason.NOT_OPENED);
    assertThat(nextHookRaw.get()).isEqualTo(List.of());
  }

  // Conexão reaproveitada do pool

  enum Ending {
    COMMIT,
    ROLLBACK,
    EXCEPTION
  }

  @ParameterizedTest
  @EnumSource(Ending.class)
  void reusedConnectionAfterAScopedTransactionSeesNothingWithoutScope(Ending ending) {
    int backend = single.plain().execute(status -> single.backendPid());

    try {
      single
          .tenants()
          .run(
              SCOPE_X1,
              status -> {
                assertThat(single.backendPid()).isEqualTo(backend);
                assertThat(single.bait().labels()).containsExactly("x1-a", "x1-b");
                switch (ending) {
                  case COMMIT -> {}
                  case ROLLBACK -> status.setRollbackOnly();
                  case EXCEPTION -> throw new IllegalStateException("failure inside the work");
                }
              });
    } catch (IllegalStateException expected) {
      assertThat(ending).isEqualTo(Ending.EXCEPTION);
    }

    single
        .plain()
        .executeWithoutResult(status -> {
          assertThat(single.backendPid()).isEqualTo(backend);
          assertThat(single.setting("app.scope")).isEmpty();
          assertThat(single.setting("app.account_id")).isEmpty();
          assertThat(single.rawLabels()).isEmpty();
        });
    assertThat(DeclaredScope.current()).isEmpty();
  }

  @Test
  void sessionVariablesWrittenByARepositoryDoNotReachTheNextTransaction() {
    int backend = single.plain().execute(status -> single.backendPid());

    single
        .tenants()
        .run(SCOPE_X1, status -> single.writer().writeOrgScopeInTheSession(PRODUCTION, ORG_Y));

    single
        .plain()
        .executeWithoutResult(status -> {
          assertThat(single.backendPid()).isEqualTo(backend);
          // Os valores ficaram na sessão e voltam com a conexão.
          assertThat(single.setting("app.scope")).isEqualTo("org");
          assertThat(single.setting("app.org_id")).isEqualTo(ORG_Y.toString());
          assertThat(single.setting("app.xact_id")).isNotEmpty();
          assertThat(single.rawLabels()).isEmpty();
          single.currentTransactionId();
          assertThat(single.rawLabels()).isEmpty();
        });
    List<String> scoped =
        single
            .tenants()
            .call(
                SCOPE_X1,
                status -> {
                  assertThat(single.backendPid()).isEqualTo(backend);
                  return single.bait().labels();
                });
    assertThat(scoped).containsExactly("x1-a", "x1-b");
    single.plain().executeWithoutResult(status -> assertThat(single.rawLabels()).isEmpty());
  }

  // Escopo: valores e recusa do banco

  @Test
  void callWithoutScopeIsRefused() {
    AtomicBoolean ran = new AtomicBoolean();
    assertRefused(
        Reason.NO_SCOPE, () -> single.tenants().call(null, status -> ran.getAndSet(true)));
    assertThat(ran).isFalse();
  }

  /**
   * A aplicação valida as mesmas regras da função antes do banco. Para ver a recusa do banco virar
   * a exceção do contexto, a função é trocada por uma que sempre recusa, numa conexão nova.
   */
  @Test
  void combinationRefusedByTheDatabaseBecomesTheTenantContextException() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "ALTER FUNCTION public.open_tenant_context(text, text, uuid, uuid)"
              + " RENAME TO open_tenant_context_kept");
      statement.execute(
          """
          CREATE FUNCTION public.open_tenant_context(text, text, uuid, uuid) RETURNS void
            LANGUAGE plpgsql AS $$
          BEGIN
            RAISE EXCEPTION USING ERRCODE = 'TC001', MESSAGE = 'invalid tenant scope';
          END
          $$
          """);
    }
    try (HikariDataSource pool = pool("app_api", 1)) {
      TenantContext tenants = new JdbcTenantContext(pool, new DataSourceTransactionManager(pool));
      AtomicBoolean ran = new AtomicBoolean();

      TenantContextException error =
          assertRefused(
              Reason.INVALID_SCOPE, () -> tenants.call(SCOPE_X1, status -> ran.getAndSet(true)));

      assertThat(ran).isFalse();
      assertThat(error.getCause()).isNull();
      assertThat(error.getMessage()).doesNotContain(ORG_X.toString()).doesNotContain(X1.toString());
    } finally {
      try (Connection admin = database.admin();
          Statement statement = admin.createStatement()) {
        statement.execute("DROP FUNCTION public.open_tenant_context(text, text, uuid, uuid)");
        statement.execute(
            "ALTER FUNCTION public.open_tenant_context_kept(text, text, uuid, uuid)"
                + " RENAME TO open_tenant_context");
      }
    }
  }

  // Contas irmãs, organizações e ambientes

  @Test
  void siblingAccountsDoNotSeeEachOtherAndTheOrgScopeSeesBoth() {
    assertThat(labelsIn(SCOPE_X1)).containsExactly("x1-a", "x1-b");
    assertThat(labelsIn(SCOPE_X2)).containsExactly("x2");
    assertThat(labelsIn(TenantScope.org(PRODUCTION, ORG_X))).containsExactly("x1-a", "x1-b", "x2");
  }

  @Test
  void insertWithTheSiblingAccountIsRefusedByTheWithCheck() {
    single
        .tenants()
        .run(
            SCOPE_X1,
            status -> {
              single.bait().insert(ORG_X, X1, PRODUCTION, "x1-new");
              assertThat(single.bait().labels()).contains("x1-new");
              status.setRollbackOnly();
            });

    single
        .tenants()
        .run(
            SCOPE_X1,
            status -> {
              assertThatThrownBy(() -> single.bait().insert(ORG_X, X2, PRODUCTION, "x2-new"))
                  .rootCause()
                  .isInstanceOfSatisfying(
                      SQLException.class,
                      error -> assertThat(error.getSQLState()).isEqualTo("42501"));
              status.setRollbackOnly();
            });

    assertThat(labelsIn(SCOPE_X2)).containsExactly("x2");
    assertThat(labelsIn(SCOPE_X1)).containsExactly("x1-a", "x1-b");
  }

  @Test
  void organizationsAndEnvironmentsDoNotSeeEachOther() {
    assertThat(labelsIn(TenantScope.org(PRODUCTION, ORG_Y)))
        .containsExactly("y1", "y2-a", "y2-b", "y2-c");
    assertThat(labelsIn(TenantScope.org(PRODUCTION, ORG_X))).doesNotContain("y1", "x3-sandbox");
    assertThat(labelsIn(TenantScope.org(SANDBOX, ORG_X))).containsExactly("x3-sandbox");
    assertThat(labelsIn(SCOPE_X3_SANDBOX)).containsExactly("x3-sandbox");
    assertThat(labelsIn(TenantScope.account(SANDBOX, ORG_X, X1))).isEmpty();
    // Organização de uma com a conta de outra: a aplicação não sabe, o banco não mostra nada.
    assertThat(labelsIn(TenantScope.account(PRODUCTION, ORG_X, Y1))).isEmpty();
  }

  // Troca de escopo da ferramenta de operação

  @Test
  void switchToTheOtherEnvironmentOfTheOrganizationReadsItAndComesBack() {
    TenantScope production = TenantScope.org(PRODUCTION, ORG_X);
    TenantScope sandbox = TenantScope.org(SANDBOX, ORG_X);

    List<String> seen =
        single
            .tenants()
            .call(
                production,
                status -> {
                  List<String> labels = new ArrayList<>(single.bait().labels());
                  labels.add("|");
                  labels.addAll(
                      single
                          .tenants()
                          .switchScope(
                              sandbox,
                              () -> {
                                assertThat(single.tenants().currentScope()).isEqualTo(sandbox);
                                return single.bait().labels();
                              }));
                  labels.add("|");
                  assertThat(single.tenants().currentScope()).isEqualTo(production);
                  labels.addAll(single.bait().labels());
                  return labels;
                });

    assertThat(seen)
        .containsExactly("x1-a", "x1-b", "x2", "|", "x3-sandbox", "|", "x1-a", "x1-b", "x2");
  }

  @Test
  void writesInBothScopesOfTheSwitchBelongToTheSameTransaction() {
    TenantScope production = TenantScope.org(PRODUCTION, ORG_X);
    TenantScope sandbox = TenantScope.org(SANDBOX, ORG_X);

    single
        .tenants()
        .run(
            production,
            status -> {
              single.bait().insert(ORG_X, X1, PRODUCTION, "switch-production");
              single
                  .tenants()
                  .switchScope(
                      sandbox,
                      () -> {
                        single.bait().insert(ORG_X, X3_SANDBOX, SANDBOX, "switch-sandbox");
                        return null;
                      });
              status.setRollbackOnly();
            });

    assertThat(labelsIn(TenantScope.org(PRODUCTION, ORG_X))).doesNotContain("switch-production");
    assertThat(labelsIn(TenantScope.org(SANDBOX, ORG_X))).containsExactly("x3-sandbox");
  }

  @Test
  void switchAcceptsOnlyAnotherOrgScopeOfTheOpenOrganization() {
    AtomicBoolean ran = new AtomicBoolean();
    TenantScope production = TenantScope.org(PRODUCTION, ORG_X);

    for (TenantScope target :
        List.of(
            TenantScope.org(SANDBOX, ORG_Y),
            TenantScope.org(PRODUCTION, ORG_Y),
            TenantScope.account(SANDBOX, ORG_X, X3_SANDBOX))) {
      single
          .tenants()
          .run(
              production,
              status ->
                  assertRefused(
                      Reason.SWITCH_REFUSED,
                      () -> single.tenants().switchScope(target, () -> ran.getAndSet(true))));
    }
    single
        .tenants()
        .run(
            SCOPE_X1,
            status ->
                assertRefused(
                    Reason.SWITCH_REFUSED,
                    () ->
                        single
                            .tenants()
                            .switchScope(
                                TenantScope.org(PRODUCTION, ORG_X), () -> ran.getAndSet(true))));
    assertRefused(
        Reason.NO_SCOPE,
        () ->
            single
                .tenants()
                .switchScope(TenantScope.org(SANDBOX, ORG_X), () -> ran.getAndSet(true)));

    assertThat(ran).isFalse();
  }

  /**
   * A troca de escopo antecipa só a conferência da cabeça da trilha. Outra restrição adiada (a isca
   * lê a tabela-isca sob a RLS) não muda de modo: roda no {@code COMMIT}, no escopo aberto naquele
   * momento, e não vê a linha gravada no outro escopo; o {@code COMMIT} falha e nada fica. Por isso
   * a lista das restrições adiadas do banco é fixa no {@code RlsCatalogIT}.
   */
  @Test
  void otherDeferredChecksAreNotRunEarlyByTheSwitch() throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE FUNCTION rls_test.bait_row_visible() RETURNS trigger LANGUAGE plpgsql"
              + " SECURITY INVOKER AS $$ BEGIN IF NOT EXISTS (SELECT 1 FROM rls_test.tenant_bait"
              + " WHERE id = NEW.id) THEN RAISE EXCEPTION USING ERRCODE = 'TB001',"
              + " MESSAGE = 'row not visible'; END IF; RETURN NULL; END $$");
      statement.execute(
          "CREATE CONSTRAINT TRIGGER bait_row_visible AFTER INSERT ON rls_test.tenant_bait"
              + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW"
              + " EXECUTE FUNCTION rls_test.bait_row_visible()");
      statement.execute("GRANT EXECUTE ON FUNCTION rls_test.bait_row_visible() TO app_api");
    }
    try {
      assertThatThrownBy(() ->
              single
                  .tenants()
                  .run(
                      TenantScope.org(SANDBOX, ORG_X),
                      status -> {
                        single.bait().insert(ORG_X, X3_SANDBOX, SANDBOX, "deferred-sandbox");
                        single
                            .tenants()
                            .switchScope(
                                TenantScope.org(PRODUCTION, ORG_X),
                                () -> {
                                  single
                                      .bait()
                                      .insert(ORG_X, X1, PRODUCTION, "deferred-production");
                                  return null;
                                });
                      }))
          .satisfies(failure -> {
            Throwable cause = failure;
            while (cause.getCause() != null) {
              cause = cause.getCause();
            }
            assertThat(cause).isInstanceOf(SQLException.class);
            assertThat(((SQLException) cause).getSQLState()).isEqualTo("TB001");
          });

      assertThat(labelsIn(TenantScope.org(SANDBOX, ORG_X))).doesNotContain("deferred-sandbox");
      assertThat(labelsIn(TenantScope.org(PRODUCTION, ORG_X)))
          .doesNotContain("deferred-production");
    } finally {
      try (Connection admin = database.admin();
          Statement statement = admin.createStatement()) {
        statement.execute("DROP TRIGGER bait_row_visible ON rls_test.tenant_bait");
        statement.execute("DROP FUNCTION rls_test.bait_row_visible()");
        statement.execute(
            "DELETE FROM rls_test.tenant_bait WHERE label IN ('deferred-sandbox',"
                + " 'deferred-production')");
      }
    }
  }

  @Test
  void failedWorkInTheSwitchLeavesTheTransactionWithoutTenantContext() {
    int before = BaitRepository.bodyCalls();

    single
        .tenants()
        .run(
            TenantScope.org(PRODUCTION, ORG_X),
            status -> {
              assertThatThrownBy(() ->
                      single
                          .tenants()
                          .switchScope(
                              TenantScope.org(SANDBOX, ORG_X),
                              () -> {
                                throw new IllegalStateException("failure inside the switch");
                              }))
                  .hasMessage("failure inside the switch");
              assertRefused(Reason.NOT_OPENED, () -> single.bait().labels());
              status.setRollbackOnly();
            });

    assertThat(BaitRepository.bodyCalls()).isEqualTo(before);
    assertThat(labelsIn(TenantScope.org(PRODUCTION, ORG_X))).containsExactly("x1-a", "x1-b", "x2");
  }

  // Transação ativa e somente leitura

  @ParameterizedTest
  @ValueSource(
      ints = {
        TransactionDefinition.PROPAGATION_SUPPORTS,
        TransactionDefinition.PROPAGATION_NOT_SUPPORTED,
        TransactionDefinition.PROPAGATION_NEVER
      })
  void contextIsNotOpenedWithoutAnActiveTransaction(int propagation) {
    AtomicBoolean ran = new AtomicBoolean();

    assertRefused(
        Reason.NO_TRANSACTION,
        () ->
            single
                .tenants()
                .call(
                    SCOPE_X1,
                    new DefaultTransactionDefinition(propagation),
                    status -> ran.getAndSet(true)));

    assertThat(ran).isFalse();
  }

  @Test
  void readOnlyTransactionOpensTheContextAndReads() {
    DefaultTransactionDefinition readOnly = new DefaultTransactionDefinition();
    readOnly.setReadOnly(true);

    single
        .tenants()
        .run(
            SCOPE_X1,
            readOnly,
            status -> {
              assertThat(single.jdbc().queryForObject("SHOW transaction_read_only", String.class))
                  .isEqualTo("on");
              assertThat(single.bait().labels()).containsExactly("x1-a", "x1-b");
            });
  }

  // Reabertura na mesma transação e transação nova

  @Test
  void sameScopeInTheSameTransactionIsAcceptedAndChangesNothing() {
    single
        .tenants()
        .run(
            SCOPE_X1,
            status -> {
              String mark = single.setting("app.xact_id");
              List<String> inner =
                  single.tenants().call(SCOPE_X1, inside -> single.bait().labels());

              assertThat(inner).containsExactly("x1-a", "x1-b");
              assertThat(single.setting("app.xact_id")).isEqualTo(mark);
              assertThat(single.setting("app.account_id")).isEqualTo(X1.toString());
              assertThat(single.bait().labels()).containsExactly("x1-a", "x1-b");
            });
  }

  static Stream<Arguments> otherScopes() {
    return Stream.of(
        Arguments.of("outra conta", SCOPE_X2),
        Arguments.of("outra organização", SCOPE_Y1),
        Arguments.of("outro ambiente", SCOPE_X3_SANDBOX),
        Arguments.of("de conta para organização", TenantScope.org(PRODUCTION, ORG_X)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("otherScopes")
  void differentScopeInTheSameTransactionIsRefusedAndThePreviousContextStays(
      String description, TenantScope other) {
    AtomicBoolean ran = new AtomicBoolean();

    List<String> after =
        single
            .tenants()
            .call(
                SCOPE_X1,
                status -> {
                  assertRefused(
                      Reason.SCOPE_CHANGED,
                      () -> single.tenants().call(other, inside -> ran.getAndSet(true)));
                  assertThat(single.setting("app.account_id")).isEqualTo(X1.toString());
                  assertThat(single.setting("app.org_id")).isEqualTo(ORG_X.toString());
                  assertThat(single.rawLabels()).containsExactly("x1-a", "x1-b");
                  return single.bait().labels();
                });

    assertThat(ran).isFalse();
    assertThat(after).containsExactly("x1-a", "x1-b");
  }

  /**
   * Uma propagação fora das constantes do Spring não escapa da conferência: dentro de uma transação
   * com contexto, outro escopo é recusado e o contexto anterior continua valendo.
   */
  @ParameterizedTest(name = "propagação {0}")
  @ValueSource(ints = {99, -1})
  void unknownPropagationInsideAScopedTransactionIsRefusedForAnotherScope(int propagation) {
    AtomicBoolean ran = new AtomicBoolean();

    List<String> after =
        single
            .tenants()
            .call(
                SCOPE_X1,
                status -> {
                  assertRefused(
                      Reason.SCOPE_CHANGED,
                      () ->
                          single
                              .tenants()
                              .call(
                                  SCOPE_Y1,
                                  new DefaultTransactionDefinition(propagation),
                                  inside -> ran.getAndSet(true)));
                  assertThat(single.setting("app.org_id")).isEqualTo(ORG_X.toString());
                  assertThat(single.rawLabels()).containsExactly("x1-a", "x1-b");
                  return single.bait().labels();
                });

    assertThat(ran).isFalse();
    assertThat(after).containsExactly("x1-a", "x1-b");
  }

  @Test
  void newTransactionOpensItsDeclaredScopeAndTheOuterKeepsItsOwn() {
    DefaultTransactionDefinition requiresNew =
        new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status -> {
              int outerBackend = pooled.backendPid();
              Inner inner =
                  pooled
                      .tenants()
                      .call(
                          SCOPE_Y1,
                          requiresNew,
                          inside -> new Inner(pooled.backendPid(), pooled.bait().labels()));
              Inner sameScope =
                  pooled
                      .tenants()
                      .call(
                          SCOPE_X1,
                          requiresNew,
                          inside -> new Inner(pooled.backendPid(), pooled.bait().labels()));

              assertThat(inner.backend()).isNotEqualTo(outerBackend);
              assertThat(inner.labels()).containsExactly("y1");
              assertThat(sameScope.labels()).containsExactly("x1-a", "x1-b");
              assertThat(pooled.backendPid()).isEqualTo(outerBackend);
              assertThat(pooled.bait().labels()).containsExactly("x1-a", "x1-b");
            });
  }

  @Test
  void newTransactionWithoutDeclaredScopeFailsEvenInsideAScopedTransaction() {
    TransactionTemplate requiresNew = pooled.plain();
    requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

    pooled
        .tenants()
        .run(
            SCOPE_X1,
            status -> {
              int before = BaitRepository.bodyCalls();
              requiresNew.executeWithoutResult(inside -> {
                assertRefused(Reason.NOT_OPENED, () -> pooled.bait().labels());
                assertThat(pooled.rawLabels()).isEmpty();
              });
              assertThat(BaitRepository.bodyCalls()).isEqualTo(before);
              assertThat(pooled.bait().labels()).containsExactly("x1-a", "x1-b");
            });
  }

  // Escopo da execução: threads, tarefas assíncronas e estresse

  @Test
  void reusedThreadIsLeftWithoutScopeAfterSuccessOrException() throws Exception {
    ExecutorService thread = Executors.newSingleThreadExecutor();
    try {
      Thread first =
          thread
              .submit(() -> {
                assertThat(labelsIn(SCOPE_X1)).containsExactly("x1-a", "x1-b");
                return Thread.currentThread();
              })
              .get(30, TimeUnit.SECONDS);
      Thread second =
          thread
              .submit(() -> {
                try {
                  single
                      .tenants()
                      .run(
                          SCOPE_Y1,
                          status -> {
                            assertThat(single.bait().labels()).containsExactly("y1");
                            throw new IllegalStateException("failure inside the work");
                          });
                } catch (IllegalStateException expected) {
                  // A execução termina com exceção.
                }
                return Thread.currentThread();
              })
              .get(30, TimeUnit.SECONDS);
      Probe next =
          thread.submit(TenantContextIT::probeWithoutDeclaration).get(30, TimeUnit.SECONDS);

      assertThat(second).isSameAs(first);
      assertThat(next.thread()).isSameAs(first);
      assertThat(next.declared()).isEmpty();
      assertThat(next.outsideTransaction()).isEqualTo(Reason.NO_SCOPE);
      assertThat(next.insidePlainTransaction()).isEqualTo(Reason.NO_SCOPE);
      assertThat(next.rawLabels()).isEmpty();
    } finally {
      thread.shutdownNow();
    }
  }

  @Test
  void asynchronousWorkStartedInsideAScopeDoesNotInheritIt() throws Exception {
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      List<Probe> probes =
          pooled
              .tenants()
              .call(
                  SCOPE_X1,
                  status -> {
                    assertThat(DeclaredScope.current()).contains(SCOPE_X1);
                    List<Probe> results = new ArrayList<>();
                    results.add(get(executor.submit(TenantContextIT::probeInPooled)));
                    results.add(
                        get(
                            CompletableFuture.supplyAsync(
                                TenantContextIT::probeInPooledUnchecked)));
                    results.add(get(startThread(Thread.ofPlatform())));
                    results.add(get(startThread(Thread.ofVirtual())));
                    return results;
                  });

      assertThat(probes)
          .hasSize(4)
          .allSatisfy(probe -> {
            assertThat(probe.declared()).isEmpty();
            assertThat(probe.outsideTransaction()).isEqualTo(Reason.NO_SCOPE);
            assertThat(probe.insidePlainTransaction()).isEqualTo(Reason.NO_SCOPE);
            assertThat(probe.rawLabels()).isEmpty();
          });
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void virtualThreadsSeeOnlyTheirOwnAccount() throws Exception {
    List<TenantScope> scopes = List.of(SCOPE_X1, SCOPE_X2, SCOPE_Y1, SCOPE_Y2);
    AtomicInteger mismatches = new AtomicInteger();
    try (ExecutorService virtualThreads = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> tasks = new ArrayList<>();
      for (int index = 0; index < 200; index++) {
        TenantScope scope = scopes.get(index % scopes.size());
        tasks.add(
            virtualThreads.submit(() -> {
              if (!visibleCountsMatch(scope)) {
                mismatches.incrementAndGet();
              }
            }));
      }
      for (Future<?> task : tasks) {
        task.get(60, TimeUnit.SECONDS);
      }
    }
    assertThat(mismatches).hasValue(0);
  }

  /**
   * Oito threads, quatro contas de duas organizações e 800 transações alternadas sobre um pool de
   * quatro conexões, que passam de uma thread para outra. Cada transação conta as linhas visíveis
   * por conta e compara com o esperado; uma em cada cinco termina com exceção depois de ler.
   */
  @Test
  void eightThreadsAlternatingFourAccountsSeeOnlyTheirOwnRows() throws Exception {
    List<TenantScope> scopes = List.of(SCOPE_X1, SCOPE_Y1, SCOPE_X2, SCOPE_Y2);
    int threads = 8;
    int transactions = 800;
    AtomicInteger checked = new AtomicInteger();
    AtomicInteger mismatches = new AtomicInteger();
    AtomicInteger leftScoped = new AtomicInteger();
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    long started;
    try {
      List<Future<?>> loops = new ArrayList<>();
      for (int thread = 0; thread < threads; thread++) {
        int offset = thread;
        loops.add(
            pool.submit(() -> {
              go.await();
              for (int index = offset; index < transactions; index += threads) {
                TenantScope scope = scopes.get(index % scopes.size());
                boolean fail = index % 5 == 0;
                try {
                  pooled
                      .tenants()
                      .run(
                          scope,
                          status -> {
                            if (!countsMatch(scope, pooled.bait().countByAccount())) {
                              mismatches.incrementAndGet();
                            }
                            checked.incrementAndGet();
                            if (fail) {
                              throw new IllegalStateException("failure after reading");
                            }
                          });
                } catch (IllegalStateException expected) {
                  // Uma em cada cinco transações termina com exceção.
                }
                if (DeclaredScope.current().isPresent()) {
                  leftScoped.incrementAndGet();
                }
              }
              return null;
            }));
      }
      started = System.nanoTime();
      go.countDown();
      for (Future<?> loop : loops) {
        loop.get(120, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    long elapsed = System.nanoTime() - started;

    assertThat(checked).hasValue(transactions);
    assertThat(mismatches).hasValue(0);
    assertThat(leftScoped).hasValue(0);
    // Latência observada, só registrada: média por transação com contexto, sem critério.
    System.out.printf(
        "tenant context stress: %d transactions, %.2f ms per transaction on average%n",
        transactions, elapsed / 1_000_000.0 / transactions * threads);
  }

  // Log e mensagens sem dado de tenant

  @Test
  void errorPathsCarryNoTenantIdentifierScopeValueOrSql() {
    List<TenantContextException> errors = new ArrayList<>();
    List<String> lines;
    try (CapturedLogs logs = CapturedLogs.start()) {
      errors.add(assertRefused(Reason.NO_SCOPE, () -> single.bait().labels()));
      errors.add(
          assertRefused(
              Reason.NO_TRANSACTION,
              () ->
                  single
                      .tenants()
                      .call(
                          SCOPE_X1,
                          new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NEVER),
                          status -> null)));
      errors.add(
          assertRefused(
              Reason.INVALID_SCOPE,
              () -> new TenantScope(TenantScope.Level.ORG, PRODUCTION, ORG_X, X1)));
      single
          .tenants()
          .run(
              SCOPE_X1,
              status ->
                  errors.add(
                      assertRefused(
                          Reason.SCOPE_CHANGED,
                          () -> single.tenants().call(SCOPE_Y1, inside -> null))));
      TransactionTemplate requiresNew = pooled.plain();
      requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
      pooled
          .tenants()
          .run(
              SCOPE_X1,
              status ->
                  requiresNew.executeWithoutResult(inside ->
                      errors.add(assertRefused(Reason.NOT_OPENED, () -> pooled.bait().labels()))));
      try {
        single
            .tenants()
            .run(
                SCOPE_X2,
                status -> {
                  throw new IllegalStateException("failure inside the work");
                });
      } catch (IllegalStateException expected) {
        // Caminho de rollback por exceção do trabalho.
      }
      lines = logs.lines();
    }

    List<String> identifiers = new ArrayList<>();
    for (UUID id : List.of(ORG_X, ORG_Y, X1, X2, X3_SANDBOX, Y1, Y2)) {
      identifiers.add(id.toString());
      identifiers.add(id.toString().replace("-", ""));
    }
    assertThat(errors).hasSize(5);
    for (TenantContextException error : errors) {
      assertThat(error.getMessage())
          .doesNotContainPattern("(?i)\\b(org|account|production|sandbox|select)\\b");
      String trace = stackTrace(error);
      assertThat(trace)
          .doesNotContain(identifiers)
          .doesNotContain("open_tenant_context", "set_config", "app.", "SELECT");
    }
    assertThat(String.join("\n", lines))
        .doesNotContain(identifiers)
        .doesNotContain("open_tenant_context", "set_config");
  }

  // Apoio

  private record Inner(int backend, List<String> labels) {}

  /** O que uma execução sem declaração encontra: escopo, recusas e as linhas que o banco mostra. */
  private record Probe(
      Thread thread,
      Optional<TenantScope> declared,
      Reason outsideTransaction,
      Reason insidePlainTransaction,
      List<String> rawLabels) {}

  private static Probe probeWithoutDeclaration() {
    return probe(single);
  }

  private static Probe probeInPooled() {
    return probe(pooled);
  }

  private static Probe probeInPooledUnchecked() {
    return probe(pooled);
  }

  private static Probe probe(App app) {
    Optional<TenantScope> declared = DeclaredScope.current();
    Reason outside = reasonOf(() -> app.bait().labels());
    Reason inside = app.plain().execute(status -> reasonOf(() -> app.bait().labels()));
    List<String> raw = app.plain().execute(status -> app.rawLabels());
    return new Probe(Thread.currentThread(), declared, outside, inside, raw);
  }

  private static Reason reasonOf(Runnable call) {
    try {
      call.run();
    } catch (TenantContextException error) {
      return error.reason();
    }
    throw new AssertionError("the call was not refused");
  }

  private static FutureTask<Probe> startThread(Thread.Builder builder) {
    FutureTask<Probe> task = new FutureTask<>(TenantContextIT::probeInPooled);
    builder.start(task);
    return task;
  }

  private static <T> T get(Future<T> future) {
    try {
      return future.get(30, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static boolean visibleCountsMatch(TenantScope scope) {
    return pooled
        .tenants()
        .call(scope, status -> countsMatch(scope, pooled.bait().countByAccount()));
  }

  private static boolean countsMatch(TenantScope scope, Map<UUID, Integer> visible) {
    return visible.equals(Map.of(scope.accountId(), ROWS_BY_ACCOUNT.get(scope.accountId())));
  }

  private static List<String> labelsIn(TenantScope scope) {
    return single.tenants().call(scope, status -> single.bait().labels());
  }

  /** Registra uma ação no afterCompletion da transação corrente, com a ordem padrão. */
  private static void afterCompletion(Runnable action) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            action.run();
          }
        });
  }

  /** Resultado da chamada ou a exceção que ela lançou, para o teste conferir fora do gancho. */
  private static Object outcomeOf(Supplier<?> call) {
    try {
      return call.get();
    } catch (RuntimeException error) {
      return error;
    }
  }

  private static DefaultTransactionDefinition newTransaction() {
    return new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** Grava na isca por SQL direto, na conta X1. */
  private static void insertRaw(String label) {
    pooled
        .jdbc()
        .update(
            "INSERT INTO rls_test.tenant_bait (id, organization_id, account_id, environment, label)"
                + " VALUES (?, ?, ?, ?, ?)",
            UUID.randomUUID(),
            ORG_X,
            X1,
            PRODUCTION,
            label);
  }

  /** Linhas da isca com o rótulo, contadas pelo administrador, que ignora a RLS. */
  private static int countAsAdmin(String labelPattern) throws SQLException {
    try (Connection admin = database.admin();
        java.sql.PreparedStatement statement =
            admin.prepareStatement(
                "SELECT count(*) FROM rls_test.tenant_bait WHERE label LIKE ?")) {
      statement.setString(1, labelPattern);
      try (java.sql.ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getInt(1);
      }
    }
  }

  /** Registra a sincronização com a ordem pedida. */
  private static void register(int order, TransactionSynchronization synchronization) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public int getOrder() {
            return order;
          }

          @Override
          public void afterCommit() {
            synchronization.afterCommit();
          }
        });
  }

  /** Registra a sincronização à frente das outras, inclusive da marca do contexto. */
  private static void registerFirst(TransactionSynchronization synchronization) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
          }

          @Override
          public void afterCommit() {
            synchronization.afterCommit();
          }

          @Override
          public void afterCompletion(int status) {
            synchronization.afterCompletion(status);
          }
        });
  }

  private static TransactionSynchronization completionProbe(AtomicReference<Object> outcome) {
    return new TransactionSynchronization() {
      @Override
      public void afterCompletion(int status) {
        outcome.set(TenantFixtureApplications.attempt(pooled.bait()::labels));
      }
    };
  }

  /** O gancho recebeu a exceção do contexto, e não uma lista, vazia ou não. */
  private static void assertRefusedOutcome(AtomicReference<Object> outcome, Reason reason) {
    assertThat(outcome.get())
        .isInstanceOfSatisfying(
            TenantContextException.class, error -> assertThat(error.reason()).isEqualTo(reason));
  }

  private static TenantContextException assertRefused(Reason reason, Callable<?> call) {
    try {
      call.call();
    } catch (TenantContextException error) {
      assertThat(error.reason()).isEqualTo(reason);
      return error;
    } catch (Exception other) {
      throw new AssertionError("unexpected exception", other);
    }
    throw new AssertionError("the call was not refused: expected " + reason);
  }

  private static String stackTrace(Throwable error) {
    StringWriter text = new StringWriter();
    error.printStackTrace(new PrintWriter(text));
    return text.toString();
  }

  private static void insertBait(
      UUID organizationId, UUID accountId, String environment, String label) throws SQLException {
    TenantFixtureApplications.insertBait(database, organizationId, accountId, environment, label);
  }

  private static HikariDataSource pool(String role, int size) throws SQLException {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(POSTGRES.getJdbcUrl());
    config.setUsername(role);
    config.setPassword(database.passwordOf(role));
    config.setMaximumPoolSize(size);
    return new HikariDataSource(config);
  }

  /** Aplicação de teste e os beans que os testes usam. */
  private record App(
      ConfigurableApplicationContext context,
      TenantContext tenants,
      BaitRepository bait,
      SessionWriterRepository writer,
      SelfTransactionalRepository selfTransactional,
      NewTransactionService newTransactions,
      JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager) {

    static App start(int poolSize) throws SQLException {
      ConfigurableApplicationContext context =
          TenantFixtureApplications.start(
              TenantApplication.class, POSTGRES, database, "app_api", poolSize);
      return new App(
          context,
          context.getBean(TenantContext.class),
          context.getBean(BaitRepository.class),
          context.getBean(SessionWriterRepository.class),
          context.getBean(SelfTransactionalRepository.class),
          context.getBean(NewTransactionService.class),
          context.getBean(JdbcTemplate.class),
          context.getBean(PlatformTransactionManager.class));
    }

    /** Transação sem escopo, aberta direto no gerenciador. */
    TransactionTemplate plain() {
      return new TransactionTemplate(transactionManager);
    }

    List<String> rawLabels() {
      return jdbc.queryForList(
          "SELECT label FROM rls_test.tenant_bait ORDER BY label", String.class);
    }

    int backendPid() {
      Integer pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
      return pid == null ? -1 : pid;
    }

    String setting(String name) {
      return jdbc.queryForObject(
          "SELECT coalesce(current_setting(?, true), '')", String.class, name);
    }

    void currentTransactionId() {
      jdbc.queryForObject("SELECT pg_current_xact_id()::text", String.class);
    }
  }

  // Sem @Configuration, para a varredura de componentes dos outros testes não a encontrar; o
  // SpringApplicationBuilder registra os métodos @Bean da classe de origem.

  /** Aplicação com a configuração automática real e os repositórios-isca. */
  @EnableAutoConfiguration
  static class TenantApplication {

    @Bean
    Clock clock() {
      return TenantFixtureApplications.clock();
    }

    @Bean
    UuidV7Generator uuidV7Generator() {
      return TenantFixtureApplications.uuidV7Generator();
    }

    @Bean
    BaitRepository baitRepository(DataSource dataSource) {
      return new BaitRepository(dataSource);
    }

    @Bean
    SessionWriterRepository sessionWriterRepository(DataSource dataSource) {
      return new SessionWriterRepository(dataSource);
    }

    @Bean
    SelfTransactionalRepository selfTransactionalRepository(DataSource dataSource) {
      return new SelfTransactionalRepository(dataSource);
    }

    @Bean
    NewTransactionService newTransactionService(DataSource dataSource) {
      return new NewTransactionService(dataSource);
    }

    @Bean
    TransactionalListeners transactionalListeners(BaitRepository bait) {
      return new TransactionalListeners(bait);
    }
  }
}
