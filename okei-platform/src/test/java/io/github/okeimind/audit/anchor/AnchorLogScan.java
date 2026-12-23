package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.verify.AnchorLeaf;
import io.github.okeimind.audit.verify.CheckpointHeader;
import io.github.okeimind.ops.CapturedLogs;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Caminhos de falha do job da âncora para a varredura de log, sem Docker: TSA fora do ar e
 * recusada, WORM fora do ar na leitura e na escrita, queda entre a WORM e o banco, objeto da WORM
 * com o carimbo, o escopo ou a chave trocados por um canário, versão extra, cauda apagada, banco à
 * frente da WORM, checkpoint regravado que não confere e as rodadas paradas seguintes, todas pelo
 * {@link AnchorJob}, que registra a falha da rodada. Os canários são gerados por código, só com
 * letras.
 */
public final class AnchorLogScan {

  private static final Logger CALLER = LoggerFactory.getLogger("io.github.okeimind.audit.caller");

  public final List<String> lines = new ArrayList<>();
  public final List<String> exceptionTexts = new ArrayList<>();
  public final List<String> controlLines = new ArrayList<>();
  public final List<String> outcomes = new ArrayList<>();

  /** Canários: no carimbo, no escopo e na chave da WORM. */
  public final Map<String, String> canaries = new LinkedHashMap<>();

  private AnchorLogScan() {
    canaries.put("token", "canarytoken" + letters());
    canaries.put("scope", "canaryscope" + letters());
    canaries.put("key", "canarykey" + letters());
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
