package io.github.okeimind.ops;

import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.privacy.InMemoryKms;
import io.github.okeimind.privacy.InMemorySignerKeyRepository;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.TestMasterKeys;
import io.github.okeimind.privacy.TestMasterKeys.MasterKey;
import io.github.okeimind.privacy.adapters.kms.LocalKmsAdapter;
import io.github.okeimind.privacy.adapters.kms.LocalKmsAutoConfiguration;
import io.github.okeimind.privacy.internal.keys.Aead;
import io.github.okeimind.privacy.internal.keys.KeyCacheSweeper;
import io.github.okeimind.privacy.internal.keys.KeyWrapping;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository.StoredSignerKey;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.SharedConfiguration;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Caminhos de falha do material de chave para a varredura de log: chave mestra recusada, subida
 * recusada no modo local, sobrescrita e chave inválida na WORM, embrulho que não abre, KEK de outro
 * KMS, chave ausente e a varredura do cache. Os canários são a chave mestra de teste, a KEK de
 * dados, a chave do signatário, a {@code wrapped_key} e a AAD, todos gerados por código. Cada
 * exceção também é registrada no log com a exceção anexada, como faria um chamador descuidado.
 */
final class KeyMaterialLogScan {

  private static final Logger CALLER = LoggerFactory.getLogger("io.github.okeimind.privacy.caller");
  private static final Logger STARTUP = LoggerFactory.getLogger(SpringApplication.class);

  final List<String> lines = new ArrayList<>();
  final List<String> exceptionTexts = new ArrayList<>();
  final Map<String, Set<String>> canaries = new LinkedHashMap<>();

  static KeyMaterialLogScan run(Path directory) throws Exception {
    KeyMaterialLogScan scan = new KeyMaterialLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise(directory);
      scan.lines.addAll(captured.lines());
    }
    return scan;
  }

  private void exercise(Path directory) throws Exception {
    // Chave mestra recusada: permissão de grupo e tamanho errado, com o canário dentro
    MasterKey master = TestMasterKeys.write(directory.resolve("master"));
    canary("master key", master.bytes());
    Files.setPosixFilePermissions(master.file(), PosixFilePermissions.fromString("rw-r-----"));
    attempt(master::kms);
    Files.setPosixFilePermissions(master.file(), PosixFilePermissions.fromString("rw-------"));
    byte[] longer = Arrays.copyOf(master.bytes(), 33);
    MasterKey tooLong = TestMasterKeys.write(directory.resolve("long"), longer);
    attempt(tooLong::kms);

    // Subida recusada no modo local, registrada como a SpringApplication registra
    new ApplicationContextRunner()
        .withUserConfiguration(SharedConfiguration.class)
        .withConfiguration(AutoConfigurations.of(LocalKmsAutoConfiguration.class))
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("api", "test"))
        .withPropertyValues(
            "okei.environment=test", LocalKmsAdapter.PROPERTY + "=" + tooLong.file())
        .run(context -> {
          Throwable failure = context.getStartupFailure();
          if (failure == null) {
            throw new AssertionError("the local KMS started with a 33-byte master key");
          }
          exceptionTexts.add(textOf(failure));
          STARTUP.error("Application run failed", failure);
        });

    // Embrulho e desembrulho com canários conhecidos
    LocalKmsAdapter kms = master.kms();
    byte[] kek = TestMasterKeys.randomBytes(32);
    canary("data key", kek);
    InMemorySignerKeyRepository repository = new InMemorySignerKeyRepository();
    var generated = kms.generateDataKey(KeyWrapping.dataKeyContext(1));
    canary("data key", generated.plaintext());
    repository.insertDataKeyIfAbsent(1, generated.wrapped(), Instant.EPOCH);
    UUID keyRef = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    byte[] signerKey = TestMasterKeys.randomBytes(32);
    canary("signer key", signerKey);
    byte[] aad = KeyWrapping.signerKeyAad(keyRef, account, KeyEnvironment.PRODUCTION);
    canary("aad", aad);
    byte[] wrapped = Aead.encrypt(Aead.key(generated.plaintext()), signerKey, aad);
    canary("wrapped key", wrapped);
    StoredSignerKey row =
        new StoredSignerKey(keyRef, account, KeyEnvironment.PRODUCTION, wrapped, 1);
    repository.insertSignerKey(row, Instant.EPOCH);

    MutableClock clock =
        new MutableClock(Instant.parse("2026-12-12T10:00:00.500Z"), ZoneOffset.UTC);
    KeyService keys = new KeyService(repository, kms, clock);
    CALLER.info("key service {} with kms {} and data key {}", keys, kms, generated);
    CALLER.info("subkeys {}", keys.subkeys(keyRef));

    repository.replace(new StoredSignerKey(keyRef, account, KeyEnvironment.SANDBOX, wrapped, 1));
    attempt(() -> new KeyService(repository, kms, clock).subkeys(keyRef));
    repository.replace(
        new StoredSignerKey(keyRef, UUID.randomUUID(), KeyEnvironment.PRODUCTION, wrapped, 1));
    attempt(() -> new KeyService(repository, kms, clock).subkeys(keyRef));
    repository.replace(
        new StoredSignerKey(
            keyRef, account, KeyEnvironment.PRODUCTION, Arrays.copyOf(wrapped, 40), 1));
    attempt(() -> new KeyService(repository, kms, clock).subkeys(keyRef));
    repository.replace(row);
    attempt(() -> new KeyService(repository, new InMemoryKms(), clock).subkeys(keyRef));
    attempt(() -> new KeyService(repository, kms, clock).subkeys(UUID.randomUUID()));
    attempt(() -> kms.unwrapDataKey(wrapped, aad));

    // Cache: vencimento, varredura agendada e retirada
    KeyCacheSweeper sweeper = new KeyCacheSweeper(keys, Duration.ofMillis(10));
    sweeper.start();
    clock.advance(Duration.ofSeconds(60));
    Thread.sleep(50);
    keys.evict(keyRef);
    sweeper.stop();

    // WORM: sobrescrita recusada e chave inválida com o canário
    LocalWormAdapter worm = new LocalWormAdapter(directory.resolve("worm"));
    worm.putIfAbsent("tombstones/production/" + keyRef, signerKey);
    attempt(() -> worm.putIfAbsent("tombstones/production/" + keyRef, wrapped));
    attempt(() ->
        worm.putIfAbsent(
            "tombstones/" + HexFormat.of().withUpperCase().formatHex(signerKey), wrapped));
    attempt(() -> worm.read("../" + HexFormat.of().formatHex(signerKey), "1"));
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
    exceptionTexts.add(textOf(failure));
    CALLER.warn("key material failure: " + failure, failure);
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

  /** Classe, mensagem e causas da exceção, como sairiam num texto qualquer. */
  static String textOf(Throwable error) {
    StringBuilder text = new StringBuilder();
    for (Throwable current = error; current != null; current = current.getCause()) {
      text.append(current).append('\n');
      for (Throwable suppressed : current.getSuppressed()) {
        text.append(suppressed).append('\n');
      }
    }
    return text.toString();
  }
}
