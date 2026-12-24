package io.github.okeimind.ops;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.audit.internal.AuditChainRepository;
import io.github.okeimind.audit.internal.ChainWriter;
import io.github.okeimind.audit.internal.DestroyedKeyEventCheck;
import io.github.okeimind.audit.internal.HashedEvent;
import io.github.okeimind.audit.internal.JdbcAuditTrail;
import io.github.okeimind.audit.internal.KeyDestroyedEventHook;
import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.DestructionScope;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.InMemorySignerKeyRepository;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.Tombstone;
import io.github.okeimind.privacy.internal.keys.SignerKeyTombstoneRepository;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Caminhos de falha da trilha para a varredura de log: recusa do banco com a linha inteira na
 * mensagem, {@code append} fora de transação, sem ator, com o ator plataforma fora dos tipos
 * automáticos e com tipo de evento inválido; as recusas do catálogo (tipo e campo desconhecidos,
 * campo pessoal em claro, caractere nulo e surrogate isolado); o evento de destruição de chave
 * recusado pelo banco; e a reprovação do item 3 do verificador de destruição. Cada campo possível
 * do {@code data} leva um canário gerado por código. O escritor real recebe o proxy de transação
 * com {@code MANDATORY}, sobre um gerenciador de transação sem banco; o repositório simula a recusa
 * do PostgreSQL. Cada exceção também é registrada no log com a exceção anexada, como faria um
 * chamador descuidado.
 */
final class AuditLogScan {

  private static final Logger CALLER = LoggerFactory.getLogger("io.github.okeimind.audit.caller");

  final List<String> lines = new ArrayList<>();
  final List<String> exceptionTexts = new ArrayList<>();
  final Map<String, String> canaries = new LinkedHashMap<>();

  /** {@code key_ref} dos achados do verificador: vão ao relatório e nunca ao log. */
  final List<UUID> verifierKeyRefs = new ArrayList<>();

  DestructionVerifier.@Nullable Report verifierReport;

  static AuditLogScan run(Path directory) {
    AuditLogScan scan = new AuditLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise();
      scan.verifier(directory);
      scan.lines.addAll(captured.lines());
    }
    return scan;
  }

  private void exercise() {
    canaries.put("cpf", LogTestData.cpf());
    canaries.put("phone", LogTestData.phone());
    canaries.put("email", LogTestData.email());
    canaries.put("name", "Canario " + UUID.randomUUID().toString().substring(0, 8));
    canaries.put("document", "documento-" + UUID.randomUUID());
    canaries.put("ip", "198.51.100." + (1 + new java.security.SecureRandom().nextInt(250)));
    canaries.put("refusal", "Recuso o documento " + UUID.randomUUID().toString().substring(0, 8));
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("cpf", canaries.get("cpf"));
    data.put("phone", canaries.get("phone"));
    data.put("email", canaries.get("email"));
    data.put("signer", Map.of("name", canaries.get("name")));
    data.put("documents", List.of(canaries.get("document")));

    UUID organization = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    TenantScope tenant = TenantScope.account("production", organization, account);
    AuditScope scope = AuditScope.envelope(UUID.randomUUID());
    InlineTransactions transactions = new InlineTransactions();
    AuditTrail trail =
        new JdbcAuditTrail(
            proxied(
                new ChainWriter(
                    new RefusingRepository(organization, account, canaries.values()),
                    new FixedTenantContext(tenant),
                    Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC)),
                transactions));
    TransactionTemplate inTransaction = new TransactionTemplate(transactions);
    AuditActor actor = AuditActor.operator(UUID.randomUUID());
    Map<String, Object> valid =
        Map.of("signer_id", UUID.randomUUID().toString(), "ip_hmac", "ab".repeat(32));

    // Recusa do banco, com a linha e os canários no texto do erro.
    attempt(() ->
        inTransaction.execute(
            status -> ActorContext.call(actor, () -> trail.append(scope, "signer.signed", valid))));
    // Fora de transação.
    attempt(() -> ActorContext.call(actor, () -> trail.append(scope, "signer.signed", valid)));
    attempt(() -> {
      trail.startChain(scope);
      return null;
    });
    // Sem ator.
    attempt(() -> inTransaction.execute(status -> trail.append(scope, "signer.signed", data)));
    // Plataforma fora dos tipos automáticos.
    attempt(() ->
        inTransaction.execute(status ->
            ActorContext.call(
                AuditActor.platform("expiration-job"),
                () -> trail.append(scope, "signer.signed", data))));
    // Tipo de evento com dado pessoal, fora do formato.
    attempt(() ->
        inTransaction.execute(status ->
            ActorContext.call(actor, () -> trail.append(scope, canaries.get("email"), data))));

    // Catálogo: campos pessoais em claro, com nome fora do tipo.
    appendInTransaction(inTransaction, actor, trail, scope, "signer.signed", data);
    // Catálogo: campo pessoal em claro no lugar do HMAC e texto da recusa em claro.
    appendInTransaction(
        inTransaction,
        actor,
        trail,
        scope,
        "signer.signed",
        Map.of("signer_id", UUID.randomUUID().toString(), "ip_hmac", canaries.get("ip")));
    appendInTransaction(
        inTransaction,
        actor,
        trail,
        scope,
        "signer.refused",
        Map.of("signer_id", UUID.randomUUID().toString(), "reason_hmac", canaries.get("refusal")));
    // Catálogo: tipo fora do catálogo.
    appendInTransaction(inTransaction, actor, trail, scope, "signer.teleported", data);
    // Caractere nulo no valor e no nome, e surrogate isolado.
    appendInTransaction(
        inTransaction,
        actor,
        trail,
        scope,
        "signer.refused",
        Map.of("reason_hmac", canaries.get("refusal") + "\u0000"));
    appendInTransaction(
        inTransaction,
        actor,
        trail,
        scope,
        "signer.refused",
        Map.of(canaries.get("cpf") + "\u0000", 1L));
    appendInTransaction(
        inTransaction,
        actor,
        trail,
        scope,
        "signer.refused",
        Map.of("signer_id", "\uD800" + canaries.get("phone")));

    // Evento de destruição de chave recusado pelo banco, com os canários no texto do erro.
    KeyDestroyedEventHook hook = new KeyDestroyedEventHook(trail);
    attempt(() ->
        inTransaction.execute(status ->
            ActorContext.call(
                AuditActor.platform("retention-purge"),
                () -> {
                  hook.tombstoneInserted(
                      new Tombstone(
                          UUID.randomUUID(),
                          Instant.parse("2026-12-12T10:00:00.123456Z"),
                          DestructionReason.DATA_SUBJECT),
                      new DestructionScope(
                          UUID.randomUUID(),
                          KeyEnvironment.PRODUCTION,
                          "envelope",
                          scope.id(),
                          organization,
                          account),
                      null);
                  return null;
                })));
  }

  private void appendInTransaction(
      TransactionTemplate inTransaction,
      AuditActor actor,
      AuditTrail trail,
      AuditScope scope,
      String type,
      Map<String, ?> data) {
    attempt(() ->
        inTransaction.execute(
            status -> ActorContext.call(actor, () -> trail.append(scope, type, data))));
  }

  /**
   * Verificador de destruição com o item 3 reprovando: lápide sem evento, evento sem lápide e dois
   * eventos para a mesma lápide. O log leva só o alerta e a contagem; os {@code key_ref} ficam no
   * relatório.
   */
  private void verifier(Path directory) {
    UUID withoutEvent = UUID.randomUUID();
    UUID withoutTombstone = UUID.randomUUID();
    UUID doubled = UUID.randomUUID();
    verifierKeyRefs.addAll(List.of(withoutEvent, withoutTombstone, doubled));
    Map<UUID, Tombstone> tombstones = new LinkedHashMap<>();
    for (UUID keyRef : List.of(withoutEvent, doubled)) {
      tombstones.put(
          keyRef,
          new Tombstone(
              keyRef, Instant.parse("2026-12-12T10:00:00Z"), DestructionReason.RETENTION));
    }
    SignerKeyTombstoneRepository main =
        new SignerKeyTombstoneRepository() {
          @Override
          public boolean insertIfAbsent(Tombstone tombstone) {
            throw new UnsupportedOperationException();
          }

          @Override
          public Map<UUID, Tombstone> all() {
            return tombstones;
          }
        };
    List<DestroyedKeyEventCheck.EventCount> events =
        new ArrayList<>(
            List.of(
                new DestroyedKeyEventCheck.EventCount(withoutTombstone, 1),
                new DestroyedKeyEventCheck.EventCount(doubled, 2)));
    events.sort((a, b) -> a.keyRef().toString().compareTo(b.keyRef().toString()));
    DestructionVerifier verifier =
        new DestructionVerifier(
            new InMemorySignerKeyRepository(),
            main,
            new LocalWormAdapter(directory.resolve("worm")),
            new SimpleMeterRegistry(),
            Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC),
            List.of(
                new DestroyedKeyEventCheck(
                    (after, limit) -> after == null ? events : List.of(), 10)));
    verifierReport = verifier.verify();
  }

  private void attempt(Supplier<?> call) {
    try {
      call.get();
      throw new IllegalStateException("the audit call did not fail");
    } catch (RuntimeException e) {
      if (e instanceof IllegalStateException
          && "the audit call did not fail".equals(e.getMessage())) {
        throw e;
      }
      CALLER.warn("audit call failed", e);
      StringWriter trace = new StringWriter();
      e.printStackTrace(new PrintWriter(trace));
      exceptionTexts.add(e + "\n" + trace);
    }
  }

  private static ChainWriter proxied(ChainWriter writer, InlineTransactions transactions) {
    ProxyFactory factory = new ProxyFactory(writer);
    factory.setProxyTargetClass(true);
    factory.addAdvice(
        new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
    return (ChainWriter) factory.getProxy();
  }

  /** Gerenciador de transação sem banco: abre e fecha a transação só na memória. */
  private static final class InlineTransactions extends AbstractPlatformTransactionManager {

    private static final long serialVersionUID = 1L;

    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected boolean isExistingTransaction(Object transaction) {
      return TransactionSynchronizationManager.isActualTransactionActive();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {}

    @Override
    protected void doCommit(DefaultTransactionStatus status) {}

    @Override
    protected void doRollback(DefaultTransactionStatus status) {}

    @Override
    protected void doSetRollbackOnly(DefaultTransactionStatus status) {}
  }

  /** Contexto de tenant já aberto num escopo fixo. */
  private record FixedTenantContext(TenantScope scope) implements TenantContext {

    @Override
    public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T extends @Nullable Object> T call(
        TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
      throw new UnsupportedOperationException();
    }

    @Override
    public TenantScope currentScope() {
      return scope;
    }

    @Override
    public <T extends @Nullable Object> T switchScope(
        TenantScope scope, java.util.function.Supplier<T> work) {
      throw new UnsupportedOperationException("the scope switch is only for the ops tool");
    }
  }

  /**
   * Repositório que acha a cabeça e recusa o evento como o PostgreSQL recusaria uma restrição: com
   * a linha inteira, e os canários, na mensagem e no detalhe.
   */
  private static final class RefusingRepository extends AuditChainRepository {

    private final UUID organization;
    private final UUID account;
    private final String row;

    RefusingRepository(UUID organization, UUID account, Iterable<String> values) {
      super(unusedDataSource());
      this.organization = organization;
      this.account = account;
      this.row = String.join(", ", values);
    }

    private static DataSource unusedDataSource() {
      return new SimpleDriverDataSource();
    }

    @Override
    public Optional<Head> lockHead(String environment, AuditScope scope) {
      return Optional.of(new Head(organization, account, 0, null));
    }

    @Override
    public void insertEvent(HashedEvent event, String hash) {
      throw new DataIntegrityViolationException(
          "ERROR: audit event does not chain; Failing row contains (" + row + ")",
          new SQLException(
              "ERROR: new row violates check constraint\n  Detail: Failing row contains ("
                  + row
                  + ")",
              "AT003"));
    }

    @Override
    public int advanceHead(String environment, AuditScope scope, long seq, String hash) {
      return 1;
    }
  }
}
