package io.github.okeimind.privacy;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.privacy.internal.keys.Aead;
import io.github.okeimind.privacy.internal.keys.KeyMaintenanceSchedules;
import io.github.okeimind.privacy.internal.keys.KeyWrapping;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.KeystoreWalCycle;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository.StoredSignerKey;
import io.github.okeimind.privacy.internal.keys.SignerKeyTombstoneRepository;
import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Caminhos de falha da destruição de chave para a varredura de log, sem banco: destruição concluída
 * e repetida, queda depois de cada passo, keystore fora, WORM fora, chamada dentro de transação,
 * união com uma fonte fora, verificador com achados e com a WORM fora, reescrita sem a trava,
 * reescrita por partição (trava perdida, tupla morta, sessão derrubada, estatística secreta,
 * atraso), verificação de partições com desvios (gatilho a mais e corpo da {@code
 * destroy_signer_key} trocado) e a recusa da conversão da tabela. Os canários são a chave do
 * signatário, a {@code wrapped_key}, a chave mestra de teste, o {@code key_ref}, o nome do gatilho,
 * o corpo da função trocada e o hash dele, o nome da regra e o da função a mais, gerados por
 * código. Cada exceção é também registrada com a exceção anexada, como faria um chamador
 * descuidado, e os rótulos de métrica entram no texto varrido.
 */
public final class DestructionLogScan {

  private static final Logger CALLER = LoggerFactory.getLogger("io.github.okeimind.privacy.caller");

  public final List<String> lines = new ArrayList<>();
  public final List<String> exceptionTexts = new ArrayList<>();
  public final List<String> meterTexts = new ArrayList<>();
  public final Map<String, Set<String>> canaries = new LinkedHashMap<>();

  /** Nomes de segmento do {@code pg_wal} que o keystore falso do ciclo de WAL devolveu. */
  public final Set<String> walSegmentNames = new LinkedHashSet<>();

  public static DestructionLogScan run(Path directory) throws Exception {
    DestructionLogScan scan = new DestructionLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise(directory);
      scan.lines.addAll(captured.lines());
    }
    return scan;
  }

  /** Lápides do principal em memória; {@code failing} faz toda operação lançar. */
  private static final class MemoryTombstones implements SignerKeyTombstoneRepository {
    private final Map<UUID, Tombstone> rows = new ConcurrentHashMap<>();
    private volatile boolean failing;

    @Override
    public boolean insertIfAbsent(Tombstone tombstone) {
      if (failing) {
        throw new IllegalStateException("main database unavailable");
      }
      return rows.putIfAbsent(tombstone.keyRef(), tombstone) == null;
    }

    @Override
    public Map<UUID, Tombstone> all() {
      if (failing) {
        throw new IllegalStateException("main database unavailable");
      }
      return Map.copyOf(rows);
    }
  }

  private void exercise(Path directory) throws Exception {
    TestMasterKeys.MasterKey master = TestMasterKeys.write(directory.resolve("master"));
    canary("master key", master.bytes());
    KmsPort kms = master.kms();
    InMemorySignerKeyRepository repository = new InMemorySignerKeyRepository();
    var generated = kms.generateDataKey(KeyWrapping.dataKeyContext(1));
    repository.insertDataKeyIfAbsent(1, generated.wrapped(), Instant.EPOCH);
    MutableClock clock =
        new MutableClock(Instant.parse("2026-12-12T10:00:00.123456Z"), ZoneOffset.UTC);
    KeyService keys = new KeyService(repository, kms, clock);
    DataSource main = mock(DataSource.class);
    when(main.getConnection()).thenReturn(mock(Connection.class));
    MemoryTombstones tombstones = new MemoryTombstones();
    WormPort worm = new LocalWormAdapter(directory.resolve("worm"));
    KeyDestruction destruction =
        new KeyDestruction(
            keys,
            repository,
            tombstones,
            worm,
            main,
            DestructionScopeResolver.NONE,
            KeyDestructionHook.NONE);

    // Destruição concluída e repetida
    UUID destroyed = insertCanaryKey(repository, generated.plaintext());
    CALLER.info("subkeys before destruction {}", keys.subkeys(destroyed));
    CALLER.info(
        "destroyed {}",
        destruction.destroy(
            destroyed,
            KeyEnvironment.PRODUCTION,
            DestructionReason.RETENTION,
            clock.instant(),
            DestructionActor.platform()));
    CALLER.info(
        "repeated {}",
        destruction.destroy(
            destroyed,
            KeyEnvironment.PRODUCTION,
            DestructionReason.CONTROLLER,
            clock.instant(),
            null));

    // Queda depois de cada passo e keystore fora antes do COMMIT
    for (KeyDestruction.Step step : KeyDestruction.Step.values()) {
      UUID keyRef = insertCanaryKey(repository, generated.plaintext());
      keys.subkeys(keyRef);
      KeyDestruction crashing =
          new KeyDestruction(
              keys,
              repository,
              tombstones,
              worm,
              main,
              DestructionScopeResolver.NONE,
              KeyDestructionHook.NONE,
              (current, ref) -> {
                if (current == step) {
                  throw current == KeyDestruction.Step.KEYSTORE_BEFORE_COMMIT
                      ? new KeystoreAccessException("destroy", "08006")
                      : new IllegalStateException("crash after " + current);
                }
              });
      attempt(() ->
          crashing.destroy(
              keyRef,
              KeyEnvironment.PRODUCTION,
              DestructionReason.DATA_SUBJECT,
              clock.instant(),
              null));
    }

    // WORM fora do ar
    UUID pending = insertCanaryKey(repository, generated.plaintext());
    WormPort refusing = mock(WormPort.class);
    when(refusing.putIfAbsent(
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
        .thenThrow(new java.io.UncheckedIOException(new java.io.IOException("read-only")));
    KeyDestruction withoutWorm =
        new KeyDestruction(
            keys,
            repository,
            tombstones,
            refusing,
            main,
            DestructionScopeResolver.NONE,
            KeyDestructionHook.NONE);
    attempt(() ->
        withoutWorm.destroy(
            pending, KeyEnvironment.SANDBOX, DestructionReason.RETENTION, clock.instant(), null));

    // Chamada dentro de transação do principal
    new TransactionTemplate(new DataSourceTransactionManager(main))
        .executeWithoutResult(status ->
            attempt(() ->
                destruction.destroy(
                    pending,
                    KeyEnvironment.SANDBOX,
                    DestructionReason.RETENTION,
                    clock.instant(),
                    null)));

    // União com o principal fora, e verificador com achados e com a WORM fora
    tombstones.failing = true;
    CALLER.info("union {}", new TombstoneUnion(destruction).apply(DestructionActor.platform()));
    tombstones.failing = false;
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    // A chave destruída volta ao keystore: o item 1 do verificador aponta
    StoredSignerKey back = repository.signerKey(pending).orElseThrow();
    repository.replace(
        new StoredSignerKey(
            destroyed, back.accountId(), back.environment(), back.wrapped(), back.kekVersion()));
    DestructionVerifier verifier =
        new DestructionVerifier(repository, tombstones, worm, registry, clock, List.of());
    CALLER.info("verifier {}", verifier.verify());
    // Pela tarefa agendada, sem o banco principal para gravar a conclusão
    PGSimpleDataSource nothing = new PGSimpleDataSource();
    nothing.setUrl("jdbc:postgresql://127.0.0.1:9/unused");
    new KeyMaintenanceSchedules(
            mock(KeystoreRewrite.class), verifier, new ControlRuns(nothing, clock))
        .verifyDestructions();
    WormPort broken = mock(WormPort.class);
    when(broken.list(org.mockito.ArgumentMatchers.anyString()))
        .thenThrow(new IllegalStateException("worm unavailable"));
    attempt(() ->
        new DestructionVerifier(repository, tombstones, broken, registry, clock, List.of())
            .verify());

    // Reescrita sem a trava, 24 h depois da última
    DataSource locked = mock(DataSource.class);
    when(locked.getConnection())
        .thenThrow(new SQLException("canceling statement due to lock timeout", "55P03"));
    KeystoreRewrite rewrite =
        new KeystoreRewrite(locked, clock, registry, KeystoreRewrite.DEFAULT_LOCK_TIMEOUT);
    clock.advance(Duration.ofHours(24));
    CALLER.info("rewrite {}", rewrite.run());

    // Keystore fora do ar na leitura dos instantes gravados, na subida
    DataSource refused = mock(DataSource.class);
    when(refused.getConnection())
        .thenThrow(
            new SQLException(
                "refused with " + canaries.get("wrapped key").iterator().next(), "08006"));
    new KeystoreRewrite(refused, clock, registry, KeystoreRewrite.DEFAULT_LOCK_TIMEOUT)
        .publishLastSuccesses();

    // Reescrita por partição e verificação de partições, com o canário nas mensagens do servidor
    String wrappedCanary = canaries.get("wrapped key").iterator().next();
    UUID keyRefCanary = UUID.randomUUID();
    String triggerName = "okei_" + LogTestData.letters(8);
    String bodyCanary = LogTestData.letters(12);
    String body =
        "\nBEGIN\n  DELETE FROM public.signer_key WHERE key_ref <> '"
            + keyRefCanary
            + "';\n  -- "
            + bodyCanary
            + "\n  RETURN true;\nEND\n";
    textCanary(
        "key ref",
        keyRefCanary.toString(),
        keyRefCanary.toString().toUpperCase(java.util.Locale.ROOT),
        keyRefCanary.toString().replace("-", ""));
    textCanary("trigger name", triggerName);
    textCanary("function body", body, bodyCanary);
    String hash =
        HexFormat.of()
            .formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    textCanary("function body hash", hash, hash.toUpperCase(java.util.Locale.ROOT));
    textCanary("function config", FakeKeystoreCatalog.SWAPPED_CONFIG);
    String ruleName = "okei_" + LogTestData.letters(8);
    String functionName = "okei_" + LogTestData.letters(8);
    textCanary("rule name", ruleName);
    textCanary("function name", functionName);
    clock.advance(Duration.ofHours(24));
    KeystoreRewrite partitioned =
        new KeystoreRewrite(
            new FakeKeystoreCatalog(wrappedCanary, triggerName, body, ruleName, functionName)
                .dataSource(),
            clock,
            registry,
            KeystoreRewrite.DEFAULT_LOCK_TIMEOUT);
    CALLER.info("partitioned rewrite {}", partitioned.run());

    // Ciclo de WAL pendente há 25 h: erro do servidor com os canários e o nome do segmento na
    // mensagem, e segmento retido. O alerta de atraso sai nos dois.
    String keyCanaries =
        canaries.get("master key").iterator().next()
            + canaries.get("signer key").iterator().next()
            + wrappedCanary;
    for (FakeWalCycleKeystore.Mode mode : FakeWalCycleKeystore.Mode.values()) {
      FakeWalCycleKeystore fake =
          new FakeWalCycleKeystore(keyCanaries, mode, clock.instant(), Duration.ofHours(25));
      KeystoreWalCycle cycle =
          new KeystoreWalCycle(
              fake.dataSource(),
              clock,
              registry,
              KeystoreRewrite.DEFAULT_LOCK_TIMEOUT,
              KeystoreRewrite.DEFAULT_RETRY_INTERVAL);
      CALLER.info("wal cycle {}", cycle.run());
      walSegmentNames.addAll(fake.segmentNames);
    }

    // Recusa da conversão para a tabela particionada: a mensagem fica na migração
    String migration =
        new String(
            java.util.Objects.requireNonNull(
                    getClass()
                        .getResourceAsStream("/db/keystore/V6__signer_key_hash_partitions.sql"))
                .readAllBytes(),
            java.nio.charset.StandardCharsets.UTF_8);
    exceptionTexts.add(migration.substring(migration.indexOf("RAISE EXCEPTION")));

    for (Meter meter : registry.getMeters()) {
      meterTexts.add(meter.getId().toString());
    }
  }

  /** Grava uma chave com material conhecido, para servir de canário. */
  private UUID insertCanaryKey(InMemorySignerKeyRepository repository, byte[] dataKey) {
    UUID keyRef = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    byte[] signerKey = TestMasterKeys.randomBytes(32);
    canary("signer key", signerKey);
    byte[] wrapped =
        Aead.encrypt(
            Aead.key(dataKey),
            signerKey,
            KeyWrapping.signerKeyAad(keyRef, account, KeyEnvironment.PRODUCTION));
    canary("wrapped key", wrapped);
    repository.insertSignerKey(
        new StoredSignerKey(keyRef, account, KeyEnvironment.PRODUCTION, wrapped, 1), Instant.EPOCH);
    return keyRef;
  }

  @FunctionalInterface
  private interface Action {
    Object run() throws Exception;
  }

  private void attempt(Action action) {
    Exception failure = null;
    try {
      action.run();
    } catch (Exception e) {
      failure = e;
    }
    if (failure == null) {
      throw new AssertionError("the failure path did not fail");
    }
    StringBuilder text = new StringBuilder();
    for (Throwable current = failure; current != null; current = current.getCause()) {
      text.append(current).append('\n');
    }
    exceptionTexts.add(text.toString());
    CALLER.warn("destruction failure: " + failure, failure);
  }

  private void textCanary(String name, String... forms) {
    Set<String> searched = canaries.computeIfAbsent(name, n -> new LinkedHashSet<>());
    for (String form : forms) {
      searched.addAll(LogTestData.loggedForms(form));
    }
  }

  private void canary(String name, byte[] bytes) {
    Set<String> forms = canaries.computeIfAbsent(name, n -> new LinkedHashSet<>());
    forms.addAll(LogTestData.loggedForms(HexFormat.of().formatHex(bytes)));
    forms.addAll(LogTestData.loggedForms(HexFormat.of().withUpperCase().formatHex(bytes)));
    forms.addAll(LogTestData.loggedForms(Base64.getEncoder().encodeToString(bytes)));
    forms.addAll(
        LogTestData.loggedForms(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)));
    forms.add(Arrays.toString(bytes));
  }
}
