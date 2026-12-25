package io.github.okeimind.audit.anchor;

import io.github.okeimind.WorkerStartupConfiguration;
import io.github.okeimind.audit.verify.AnchorLeaf;
import io.github.okeimind.audit.verify.CheckpointHeader;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.ControlStartupRun;
import io.github.okeimind.shared.FakeControlRuns;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.WormBucketLock;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormException;
import io.github.okeimind.shared.WormLockMode;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.WormRetention;
import io.github.okeimind.shared.adapters.worm.S3WormAutoConfiguration;
import io.github.okeimind.shared.adapters.worm.SimulatedS3;
import io.github.okeimind.shared.adapters.worm.SimulatedWorm;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.mockito.Mockito;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Caminhos de falha do job da âncora para a varredura de log, sem Docker: TSA fora do ar e
 * recusada, WORM fora do ar na leitura e na escrita, queda entre a WORM e o banco, objeto da WORM
 * com o carimbo, o escopo ou a chave trocados por um canário, versão extra, cauda apagada, banco à
 * frente da WORM, checkpoint regravado que não confere e as rodadas paradas seguintes, todas pelo
 * {@link AnchorJob}, que registra a falha da rodada. Também a conferência diária (linha com o
 * carimbo canário, versão extra, versões fora do modo compliance, chave canário e WORM fora do ar;
 * e a mesma divergência em duas conferências, com o carimbo e a chave da linha trocados) e a subida
 * do {@code worker} recusada sem {@code WormPort}, com um bucket fora do modo compliance, sem os
 * beans da âncora e com a WORM do provedor pela metade. E o adaptador do provedor sobre o servidor
 * S3 simulado, com o canário na chave de acesso, no segredo e na chave da WORM: gravação e
 * consultas recusadas, corpo ilegível, conexão derrubada, chave de outro ambiente e marcador de
 * exclusão. O corpo de erro do servidor repete o bucket, a chave e a chave de acesso. Os canários
 * são gerados por código, só com letras.
 */
public final class AnchorLogScan {

  private static final Logger CALLER = LoggerFactory.getLogger("io.github.okeimind.audit.caller");

  public final List<String> lines = new ArrayList<>();
  public final List<String> exceptionTexts = new ArrayList<>();
  public final List<String> controlLines = new ArrayList<>();
  public final List<String> outcomes = new ArrayList<>();

  /** Corpos de erro que o servidor simulado mandou ao adaptador do provedor. */
  public final List<String> providerErrorBodies = new ArrayList<>();

  /** Rótulos das métricas da âncora depois das falhas. */
  public final List<String> metricTags = new ArrayList<>();

  /** Canários: no carimbo, no escopo, na chave da WORM e na credencial do provedor. */
  public final Map<String, String> canaries = new LinkedHashMap<>();

  private AnchorLogScan() {
    canaries.put("token", "canarytoken" + letters());
    canaries.put("scope", "canaryscope" + letters());
    canaries.put("key", "canarykey" + letters());
    canaries.put("access key", "canaryaccess" + letters());
    canaries.put("secret key", "canarysecret" + letters());
  }

  /** Hexadecimal com os dígitos trocados por letras, para a máscara de PII não o confundir. */
  private static String letters() {
    byte[] random = new byte[10];
    new SecureRandom().nextBytes(random);
    StringBuilder text = new StringBuilder();
    for (char c : HexFormat.of().formatHex(random).toCharArray()) {
      text.append(Character.isDigit(c) ? (char) ('g' + (c - '0')) : c);
    }
    return text.toString();
  }

  public static AnchorLogScan run() {
    AnchorLogScan scan = new AnchorLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise();
      scan.lines.addAll(captured.lines());
    }
    try (CapturedLogs captured = CapturedLogs.start()) {
      CALLER.warn("control " + scan.canaries.get("token"));
      scan.controlLines.addAll(captured.lines());
    }
    return scan;
  }

  private void exercise() {
    Instant start = Instant.parse("2026-12-19T10:00:00.500Z");

    // TSA fora do ar e recusada; WORM fora do ar na leitura e na escrita
    for (FakeTimestamps.Mode mode :
        List.of(FakeTimestamps.Mode.UNAVAILABLE, FakeTimestamps.Mode.INVALID)) {
      UnitRig rig = new UnitRig(start);
      rig.store.heads("production", List.of(UnitRig.head("a", 1)));
      rig.timestamps.mode = mode;
      job(rig, rig.checkpointer());
    }
    for (boolean reads : List.of(true, false)) {
      UnitRig rig = new UnitRig(start);
      rig.store.heads("production", List.of(UnitRig.head("a", 1)));
      SwitchableWorm worm = new SwitchableWorm(rig.worm);
      worm.failReads = reads;
      worm.failWrites = !reads;
      job(
          rig,
          new Checkpointer(
              rig.store, worm, rig.timestamps, rig.clock, rig.metrics, Checkpointer.Hooks.NONE));
    }

    // Queda entre a WORM e o banco, com a exceção registrada pelo job
    UnitRig crash = new UnitRig(start);
    crash.store.heads("production", List.of(UnitRig.head("a", 1)));
    job(
        crash,
        crash.checkpointer(
            new Checkpointer.Hooks(
                () -> {},
                () -> {
                  throw new IllegalStateException(
                      "crash with " + canaries.get("key") + " " + canaries.get("token"));
                })));

    // Objeto da WORM com o carimbo trocado: regravado, folha que não confere, paradas seguintes
    UnitRig restored = new UnitRig(start);
    AnchorLeaf head = UnitRig.head("a", 1);
    restored.store.heads("production", List.of(head));
    restored.worm.putIfAbsent(
        CheckpointWorm.key("production", 1),
        CheckpointObject.encode(
            withToken(
                Checkpointer.build("production", List.of(head), null, start),
                canaries.get("token").getBytes(StandardCharsets.UTF_8))));
    for (int round = 0; round < 3; round++) {
      job(restored, restored.checkpointer());
      restored.clock.advance(Duration.ofMinutes(5));
    }

    // Escopo trocado por um canário dentro do objeto
    UnitRig scope = new UnitRig(start);
    String object =
        new String(
            CheckpointObject.encode(
                withToken(
                    Checkpointer.build("production", List.of(head), null, start), new byte[1])),
            StandardCharsets.UTF_8);
    scope.worm.putIfAbsent(
        CheckpointWorm.key("production", 1),
        object
            .replace(head.scope().opaque(), "envelope:" + canaries.get("scope"))
            .getBytes(StandardCharsets.UTF_8));
    job(scope, scope.checkpointer());

    // Chave com canário no prefixo do ambiente
    UnitRig key = new UnitRig(start);
    key.worm.putIfAbsent("checkpoints/production/" + canaries.get("key"), new byte[] {1});
    job(key, key.checkpointer());

    // Versão extra, cauda apagada, último diferente e banco à frente
    UnitRig tail = new UnitRig(start);
    tail.store.heads("production", List.of(head));
    job(tail, tail.checkpointer());
    tail.clock.advance(Duration.ofHours(1));
    job(tail, tail.checkpointer());
    tail.clock.advance(Duration.ofHours(1));
    job(tail, tail.checkpointer());
    tail.store.checkpoints.get("production").remove(3L);
    tail.store.checkpoints.get("production").remove(2L);
    tail.clock.advance(Duration.ofHours(1));
    job(tail, tail.checkpointer());
    tail.worm.appendVersion(
        CheckpointWorm.key("production", 3),
        canaries.get("token").getBytes(StandardCharsets.UTF_8));
    tail.store.acknowledge("production");
    job(tail, tail.checkpointer());

    UnitRig ahead = new UnitRig(start);
    ahead.store.insert(
        "production",
        withToken(Checkpointer.build("production", List.of(head), null, start), new byte[1])
            .withWorm(CheckpointWorm.key("production", 1), "1"));
    job(ahead, ahead.checkpointer());

    // Conferência diária: linha com o carimbo trocado por um canário (divergência e parada), versão
    // extra com o canário, versões fora do modo compliance, chave canário no prefixo e WORM fora do
    // ar, todas pelo AnchorConferenceJob
    UnitRig daily = new UnitRig(start);
    daily.store.heads("production", List.of(head));
    job(daily, daily.checkpointer());
    StoredCheckpoint written = daily.store.checkpoints.get("production").get(1L);
    daily
        .store
        .checkpoints
        .get("production")
        .put(1L, withToken(written, canaries.get("token").getBytes(StandardCharsets.UTF_8)));
    daily.worm.appendVersion(
        CheckpointWorm.key("production", 1),
        canaries.get("token").getBytes(StandardCharsets.UTF_8));
    daily.worm.putIfAbsent("checkpoints/production/" + canaries.get("key"), new byte[] {1});
    daily.worm.retentionOfEveryVersion(new WormRetention(WormLockMode.NONE, null));
    WormCompliance compliance = new WormCompliance(Duration.ofDays(3650), false);
    conference(
        daily,
        new AnchorConference(
            daily.store,
            daily.worm,
            compliance,
            Duration.ofMinutes(75),
            daily.clock,
            daily.metrics,
            unreachableRuns(daily)));
    startupRun(unreachableRuns(daily));
    startupRun(FakeControlRuns.empty().runs());
    SwitchableWorm down = new SwitchableWorm(daily.worm);
    down.failReads = true;
    conference(
        daily,
        new AnchorConference(
            daily.store,
            down,
            compliance,
            Duration.ofMinutes(75),
            daily.clock,
            daily.metrics,
            unreachableRuns(daily)));

    // Divergência repetida: a linha 2 com o carimbo e a chave trocados por canários, conferida duas
    // vezes pela mesma instância, com a marca no 1. No log também se procura o prefixo da chave
    // real, porque a máscara cobre os 20 dígitos do id
    UnitRig repeated = new UnitRig(start);
    repeated.store.heads("production", List.of(head));
    job(repeated, repeated.checkpointer());
    repeated.clock.advance(Duration.ofHours(1));
    job(repeated, repeated.checkpointer());
    repeated
        .store
        .checkpoints
        .get("production")
        .computeIfPresent(
            2L,
            (id, row) ->
                withToken(row, canaries.get("token").getBytes(StandardCharsets.UTF_8))
                    .withWorm("checkpoints/production/" + canaries.get("key"), "1"));
    canaries.put("key prefix", CheckpointWorm.prefix("production"));
    AnchorConference held =
        new AnchorConference(
            repeated.store,
            repeated.worm,
            compliance,
            Duration.ofMinutes(75),
            repeated.clock,
            repeated.metrics,
            unreachableRuns(repeated));
    for (int day = 0; day < 2; day++) {
      conference(repeated, held);
      repeated.clock.advance(Duration.ofDays(1));
    }

    repeated.registry.getMeters().forEach(meter -> metricTags.add(meter.getId().toString()));

    // Banco fora do ar na leitura do último checkpoint, na subida
    javax.sql.DataSource database = org.mockito.Mockito.mock(javax.sql.DataSource.class);
    try {
      org.mockito.Mockito.when(database.getConnection())
          .thenThrow(new java.sql.SQLException("refused for " + canaries.get("secret key")));
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
    new Checkpointer(
            new JdbcAnchorStore(database),
            repeated.worm,
            repeated.timestamps,
            repeated.clock,
            repeated.metrics,
            Checkpointer.Hooks.NONE)
        .publishLastCheckpoints();

    // Relógio adiantado numa gravação e corrigido depois: anomalia de relógio na rodada seguinte
    UnitRig skewed = new UnitRig(start);
    skewed.store.heads("production", List.of(UnitRig.head("a", 1)));
    job(skewed, skewed.checkpointer());
    skewed.clock.advance(Duration.ofDays(-30));
    job(skewed, skewed.checkpointer());
    skewed.registry.getMeters().forEach(meter -> metricTags.add(meter.getId().toString()));

    provider(start);

    // Subida do worker recusada: sem WormPort, com o bucket configurado com um canário, e com o
    // bucket de um ambiente fora do modo compliance
    ApplicationContextRunner worker =
        new ApplicationContextRunner()
            .withUserConfiguration(WorkerStartupConfiguration.class)
            .withInitializer(context -> context.getEnvironment().setActiveProfiles("worker"))
            .withPropertyValues(
                "okei.environment=production",
                "okei.worm.minimum-retention=P3650D",
                "okei.worm.provider.production.bucket=" + canaries.get("key"));
    worker.run(context -> refused(context.getStartupFailure()));
    // A WORM em compliance, sem a TSA; e a do provedor pela metade
    worker
        .withBean(
            io.github.okeimind.shared.WormPort.class,
            io.github.okeimind.shared.adapters.worm.VersionAppendingWorm::new)
        .run(context -> refused(context.getStartupFailure()));
    worker
        .withConfiguration(AutoConfigurations.of(S3WormAutoConfiguration.class))
        .withPropertyValues(
            "okei.worm.provider.endpoint=" + canaries.get("key"),
            "okei.worm.provider.region=us-east-1",
            "okei.worm.provider.access-key=" + canaries.get("access key"),
            "okei.worm.provider.secret-key=" + canaries.get("secret key"),
            "okei.worm.provider.sandbox.bucket=" + canaries.get("key"))
        .run(context -> refused(context.getStartupFailure()));
    worker
        .withBean(
            io.github.okeimind.shared.TimestampPort.class,
            () -> new FakeTimestamps(new MutableClock(start, ZoneOffset.UTC)))
        .withBean(
            io.github.okeimind.shared.WormPort.class,
            () ->
                new io.github.okeimind.shared.adapters.worm.VersionAppendingWorm()
                    .bucketLock(
                        WormEnvironment.SANDBOX,
                        new WormBucketLock(WormLockMode.GOVERNANCE, Duration.ofDays(3650))))
        .run(context -> refused(context.getStartupFailure()));
  }

  /** Falhas e avisos do adaptador do provedor, direto e pelo job. */
  private void failing(Runnable call) {
    try {
      call.run();
    } catch (WormException e) {
      StringWriter trace = new StringWriter();
      e.printStackTrace(new PrintWriter(trace));
      exceptionTexts.add(e.getMessage() + trace);
    }
  }

  private void provider(Instant start) {
    MutableClock clock = new MutableClock(start, ZoneOffset.UTC);
    try (SimulatedWorm simulated =
        SimulatedWorm.start(clock, canaries.get("access key"), canaries.get("secret key"))) {
      SimulatedS3 server = simulated.server;
      WormPort worm = simulated.conditional();
      String key = "checkpoints/production/" + canaries.get("key");
      String version = worm.putIfAbsent(key, new byte[] {1});
      List<Runnable> calls =
          List.of(
              () -> worm.putIfAbsent(key + "-other", new byte[] {1}),
              () -> worm.read(key, version),
              () -> worm.list("checkpoints/"),
              () -> worm.versions(key),
              () -> worm.retention(key, version),
              () -> worm.bucketLock(WormEnvironment.PRODUCTION));
      List<String> operations =
          List.of(
              "PutObject",
              "GetObjectVersion",
              "ListObjectVersions",
              "GetObjectRetention",
              "GetObjectLockConfiguration");
      List<Consumer<String>> failures =
          List.of(
              operation -> server.failing(operation, 403, "AccessDenied", Integer.MAX_VALUE),
              operation -> server.failing(operation, 503, "SlowDown", Integer.MAX_VALUE),
              operation -> server.failing(operation, 500, canaries.get("key"), Integer.MAX_VALUE),
              operation -> server.answering(operation, "<Broken>" + canaries.get("key")),
              server::droppingBeforeTheResponse);
      for (Consumer<String> failure : failures) {
        server.healthy();
        operations.forEach(failure);
        calls.forEach(this::failing);
        // Só a gravação: com a listagem falhando junto, ela nem sai
        server.healthy();
        failure.accept("PutObject");
        failing(() -> worm.putIfAbsent(key + "-put", new byte[] {1}));
        operations.forEach(failure);
        UnitRig rig = new UnitRig(start);
        rig.store.heads("production", List.of(UnitRig.head("a", 1)));
        job(
            rig,
            new Checkpointer(
                rig.store, worm, rig.timestamps, rig.clock, rig.metrics, Checkpointer.Hooks.NONE));
        rig.registry.getMeters().forEach(meter -> metricTags.add(meter.getId().toString()));
      }
      server.healthy();
      providerErrorBodies.addAll(server.errorBodies());

      server.write(simulated.production, "checkpoints/sandbox/" + canaries.get("key"), new byte[1]);
      server.mark(simulated.production, key);
      worm.list("checkpoints/");
    }
  }

  private void refused(Throwable failure) {
    if (failure == null) {
      throw new IllegalStateException("the worker must not start");
    }
    StringWriter trace = new StringWriter();
    failure.printStackTrace(new PrintWriter(trace));
    exceptionTexts.add(failure.getMessage() + trace);
    CALLER.warn("worker refused: failure={}", failure.getClass().getName());
  }

  /** Conclusões que nunca se gravam: a linha de log da falha entra na varredura. */
  private static ControlRuns unreachableRuns(UnitRig rig) {
    org.postgresql.ds.PGSimpleDataSource nothing = new org.postgresql.ds.PGSimpleDataSource();
    nothing.setUrl("jdbc:postgresql://127.0.0.1:9/unused");
    return new ControlRuns(nothing, rig.clock);
  }

  /**
   * Primeira rodada da subida e a espera da repetição, com uma falha que traz os canários na
   * mensagem. Sem o banco, a rodada nem começa: é a leitura que se repete.
   */
  private void startupRun(ControlRuns runs) {
    ControlStartupRun startup =
        new ControlStartupRun(
            runs,
            ControlRuns.Control.ANCHOR_CONFERENCE,
            List.of("sandbox"),
            () -> Duration.ofDays(1),
            ControlStartupRun.DEFAULT_RETRY_INTERVAL,
            (environment, known) -> {
              throw new IllegalStateException(
                  "failed with " + canaries.get("key") + " " + canaries.get("token"));
            });
    startup.onApplicationEvent(Mockito.mock(ApplicationReadyEvent.class));
    try {
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (startup.untilRetry("sandbox").isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      startup.destroy();
    }
  }

  private void conference(UnitRig rig, AnchorConference conference) {
    try {
      new AnchorConferenceJob(conference, unreachableRuns(rig)).confer();
    } catch (RuntimeException e) {
      StringWriter trace = new StringWriter();
      e.printStackTrace(new PrintWriter(trace));
      exceptionTexts.add(e.getMessage() + trace);
    }
    for (String environment : List.of("production", "sandbox")) {
      outcomes.add(
          environment + " halts=" + rig.store.halts.getOrDefault(environment, List.of()).size());
    }
  }

  private void job(UnitRig rig, Checkpointer checkpointer) {
    AnchorJob job = new AnchorJob(checkpointer);
    try {
      job.checkpoint();
    } catch (RuntimeException e) {
      StringWriter trace = new StringWriter();
      e.printStackTrace(new PrintWriter(trace));
      exceptionTexts.add(e.getMessage() + trace);
    }
    for (String environment : List.of("production", "sandbox")) {
      outcomes.add(
          environment + " halts=" + rig.store.halts.getOrDefault(environment, List.of()).size());
    }
  }

  private static StoredCheckpoint withToken(StoredCheckpoint checkpoint, byte[] token) {
    CheckpointHeader header = checkpoint.header();
    return new StoredCheckpoint(
        header,
        checkpoint.checkpointHash(),
        token,
        header.createdAt(),
        checkpoint.leaves(),
        checkpoint.wormKey(),
        checkpoint.wormVersionId());
  }
}
