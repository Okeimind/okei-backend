package io.github.okeimind.ops.cli;

import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditRejectedException;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.iam.ApiKey;
import io.github.okeimind.iam.OrganizationCredentials;
import io.github.okeimind.iam.internal.OperatorRepository;
import io.github.okeimind.iam.operator.OperatorIdentity;
import io.github.okeimind.iam.operator.Operators;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.Organizations;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Os comandos da ferramenta montados sobre implementações em memória, sem banco: contexto de tenant
 * que simula a transação e o {@code COMMIT}, trilha, organizações, credenciais e operadores. Cada
 * implementação pode ser trocada para falhar, inclusive com a mensagem de driver do PostgreSQL
 * ({@code Failing row contains}) carregando um canário.
 */
public final class OpsToolFakes {

  /** Saída de uma execução. */
  public record Output(int exit, String out, String err) {}

  public final Map<UUID, String> operatorStatuses = new HashMap<>();
  public final Map<UUID, Organizations.Status> organizationStatuses = new HashMap<>();
  public final List<String> appended = new ArrayList<>();
  public @Nullable RuntimeException commitFailure;
  public @Nullable RuntimeException organizationFailure;
  public @Nullable RuntimeException appendFailure;
  public @Nullable String failingEventType;
  public @Nullable RuntimeException registryFailure;
  public @Nullable String lastKey;

  private final Clock clock =
      Clock.fixed(Instant.parse("2026-12-14T09:30:00.123Z"), ZoneOffset.UTC);
  private final SecureRandom random = new SecureRandom();

  public UUID activeOperator() {
    UUID id = UUID.randomUUID();
    operatorStatuses.put(id, "active");
    return id;
  }

  /** Roda o comando com as saídas dadas e devolve o código de saída. */
  public int execute(PrintStream out, PrintStream err, String... args) {
    try {
      return commands().execute(CommandLine.parse(args), out, err);
    } catch (CommandLine.UsageException usage) {
      throw new AssertionError(usage);
    }
  }

  /** Roda o comando como a ferramenta, com os argumentos já conferidos. */
  public Output run(String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int exit;
    try (PrintStream o = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream e = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      try {
        exit = commands().execute(CommandLine.parse(args), o, e);
      } catch (CommandLine.UsageException usage) {
        throw new AssertionError(usage);
      }
    }
    return new Output(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  /** Falha de gravação como a que o PostgreSQL devolve, com a linha recusada na mensagem. */
  public static DataIntegrityViolationException driverFailure(String canary, String sqlState) {
    String message =
        "ERROR: new row for relation \"organization\" violates check constraint"
            + " Detail: Failing row contains ("
            + canary
            + ", active, 2026-12-14 09:30:00).";
    return new DataIntegrityViolationException(message, new SQLException(message, sqlState));
  }

  private OpsCommands commands() {
    TenantContext tenants = new FakeTenants();
    OperatorRepository repository = new FakeOperators();
    OperatorIdentity identity = new OperatorIdentity(repository);
    Operators operators = new Operators(repository, identity, new FakeTransactions(), clock);
    OrganizationOperations operations =
        new OrganizationOperations(
            tenants, new FakeTrail(), new FakeOrganizations(), new FakeCredentials(), identity);
    return new OpsCommands(tenants, operations, operators, new UuidV7Generator(clock), clock);
  }

  /** Transação simulada: o trabalho roda com transação ativa e o COMMIT pode falhar. */
  private final class FakeTenants implements TenantContext {

    private @Nullable TenantScope current;

    @Override
    public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
      return call(scope, TransactionDefinition.withDefaults(), work);
    }

    @Override
    public <T extends @Nullable Object> T call(
        TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      current = scope;
      try {
        T result = work.doInTransaction(new SimpleTransactionStatus());
        if (commitFailure != null) {
          throw commitFailure;
        }
        return result;
      } finally {
        current = null;
        TransactionSynchronizationManager.setActualTransactionActive(false);
      }
    }

    @Override
    public TenantScope currentScope() {
      if (current == null) {
        throw new IllegalStateException("no scope");
      }
      return current;
    }

    @Override
    public <T extends @Nullable Object> T switchScope(TenantScope scope, Supplier<T> work) {
      TenantScope previous = currentScope();
      current = scope;
      try {
        return work.get();
      } finally {
        current = previous;
      }
    }
  }

  private final class FakeTrail implements AuditTrail {

    @Override
    public void startChain(AuditScope scope) {}

    @Override
    public AppendedEvent append(
        AuditScope scope, String type, Map<String, ? extends @Nullable Object> data) {
      if (appendFailure != null && (failingEventType == null || failingEventType.equals(type))) {
        throw appendFailure;
      }
      appended.add(type);
      return new AppendedEvent("production", scope, appended.size(), "0".repeat(64), type);
    }
  }

  private final class FakeOrganizations implements Organizations {

    private final Map<UUID, Status> statuses = organizationStatuses;

    @Override
    public void create(UUID id, String name, Instant createdAt) {
      if (organizationFailure != null) {
        throw organizationFailure;
      }
      statuses.put(id, Status.ACTIVE);
    }

    @Override
    public Optional<Status> status(UUID id) {
      return Optional.of(statuses.getOrDefault(id, Status.ACTIVE));
    }

    @Override
    public int changeStatus(UUID id, Status status) {
      statuses.put(id, status);
      return 1;
    }
  }

  private final class FakeCredentials implements OrganizationCredentials {

    @Override
    public Issued issue(UUID id, UUID organizationId, String environment, Instant createdAt) {
      byte[] keyId = new byte[16];
      byte[] secret = new byte[32];
      random.nextBytes(keyId);
      random.nextBytes(secret);
      String prefix = environment.equals("production") ? "ak_live_" : "ak_test_";
      String key =
          prefix
              + HexFormat.of().formatHex(keyId)
              + "."
              + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
      lastKey = key;
      return new Issued(id, HexFormat.of().formatHex(keyId), ApiKey.of(key), SCOPES);
    }
  }

  private final class FakeOperators implements OperatorRepository {

    @Override
    public Optional<String> lockStatus(UUID id) {
      return Optional.ofNullable(operatorStatuses.get(id));
    }

    @Override
    public Optional<String> lockStatusForUpdate(UUID id) {
      return lockStatus(id);
    }

    @Override
    public boolean tryLockRegistry() {
      if (registryFailure != null) {
        throw registryFailure;
      }
      return true;
    }

    @Override
    public boolean isEmpty() {
      return operatorStatuses.isEmpty();
    }

    @Override
    public long countActive() {
      return operatorStatuses.values().stream().filter("active"::equals).count();
    }

    @Override
    public void insert(UUID id, String displayName, Instant createdAt, @Nullable UUID createdBy) {
      operatorStatuses.put(id, "active");
    }

    @Override
    public int deactivate(UUID id, Instant changedAt, UUID changedBy) {
      return operatorStatuses.replace(id, "active", "inactive") ? 1 : 0;
    }
  }

  /** Gerenciador de transação que só marca a transação ativa durante o trabalho. */
  private static final class FakeTransactions implements PlatformTransactionManager {

    @Override
    public TransactionStatus getTransaction(@Nullable TransactionDefinition definition) {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      return new SimpleTransactionStatus();
    }

    @Override
    public void commit(TransactionStatus status) {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Override
    public void rollback(TransactionStatus status) {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  /** Falha do {@code COMMIT} como o gerenciador de transação a entrega. */
  public static TransactionSystemException commitFailure(String sqlState) {
    return new TransactionSystemException(
        "Could not commit", new SQLException("commit failed", sqlState));
  }

  /** Recusa da trilha com o SQLSTATE, como o escritor da cadeia a entrega. */
  public static AuditRejectedException auditFailure(String sqlState) {
    return new AuditRejectedException(AuditRejectedException.Reason.WRITE_FAILED, sqlState);
  }
}
