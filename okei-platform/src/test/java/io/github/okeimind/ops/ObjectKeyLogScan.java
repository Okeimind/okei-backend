package io.github.okeimind.ops;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.PresignedPut;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.StoragePort;
import io.github.okeimind.files.StoredObject;
import io.github.okeimind.tenancy.TenantScope;
import io.github.okeimind.tenancy.environment.EnvironmentStorageAccess;
import io.github.okeimind.tenancy.environment.ObjectKeyRefusedException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Caminhos de recusa do acesso ao storage por ambiente para a varredura de log: chave de outro
 * ambiente, sem o segmento de ambiente, com sufixo, em maiúsculas e fora do formato, nas quatro
 * operações. O canário é um segmento da chave, gerado por código. Cada recusa também é registrada
 * no log com a exceção anexada, como faria um chamador descuidado.
 */
final class ObjectKeyLogScan {

  private static final Logger CALLER = LoggerFactory.getLogger("io.github.okeimind.files.caller");

  final List<String> lines = new ArrayList<>();
  final List<String> exceptionTexts = new ArrayList<>();
  final List<String> controlLines = new ArrayList<>();
  final String canary = "canary" + lettersOnly(new SecureRandom().generateSeed(12));
  int portCalls;

  /**
   * Hexadecimal com os dígitos 0 a 9 trocados pelas letras g a p. Sem dígitos, a máscara de PII não
   * confunde o canário com telefone ou documento, e o controle não depende do sorteio.
   */
  static String lettersOnly(byte[] random) {
    StringBuilder text = new StringBuilder();
    for (char c : HexFormat.of().formatHex(random).toCharArray()) {
      text.append(Character.isDigit(c) ? (char) ('g' + (c - '0')) : c);
    }
    return text.toString();
  }

  static ObjectKeyLogScan run() {
    ObjectKeyLogScan scan = new ObjectKeyLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise();
      scan.lines.addAll(captured.lines());
    }
    // Controle: o canário escrito de propósito aparece na captura.
    try (CapturedLogs captured = CapturedLogs.start()) {
      CALLER.warn("control segment " + scan.canary);
      scan.controlLines.addAll(captured.lines());
    }
    return scan;
  }

  private void exercise() {
    UUID organization = UUID.randomUUID();
    TenantScope sandbox = TenantScope.account("sandbox", organization, UUID.randomUUID());
    EnvironmentStorageAccess access = new EnvironmentStorageAccess(new CountingPort());
    List<String> keys =
        List.of(
            "production/" + canary,
            canary + "/original",
            "sandboxx/" + canary,
            "SANDBOX/" + canary,
            "sandbox/" + canary + "/a b",
            "sandbox/" + canary + "/..");
    for (String key : keys) {
      record(() -> access.get(sandbox, DataClass.DOCUMENTS, key));
      record(() -> access.put(sandbox, DataClass.MANIFESTS, key, new byte[] {1}, "x/y"));
      record(() -> access.delete(sandbox, DataClass.ANCHORS, key));
      record(() -> access.presignPut(sandbox, DataClass.EVIDENCE_IMAGES, key));
    }
    record(() -> access.key(sandbox, canary, ".."));
  }

  private void record(Runnable call) {
    try {
      call.run();
      throw new IllegalStateException("the storage access accepted a refused key");
    } catch (ObjectKeyRefusedException refusal) {
      StringWriter trace = new StringWriter();
      refusal.printStackTrace(new PrintWriter(trace));
      exceptionTexts.add(String.valueOf(refusal.getMessage()) + refusal + trace);
      CALLER.warn("storage access refused: " + refusal.getMessage(), refusal);
    }
  }

  /** Porta que só conta: nenhum caso desta varredura deve chegar a ela. */
  private final class CountingPort implements StoragePort {

    @Override
    public StoredObject put(
        StorageEnvironment environment,
        DataClass dataClass,
        String key,
        byte[] content,
        String contentType) {
      portCalls++;
      return new StoredObject(UUID.randomUUID(), key);
    }

    @Override
    public byte[] get(StorageEnvironment environment, DataClass dataClass, String key) {
      portCalls++;
      return new byte[0];
    }

    @Override
    public void delete(StorageEnvironment environment, DataClass dataClass, String key) {
      portCalls++;
    }

    @Override
    public PresignedPut presignPut(
        StorageEnvironment environment, DataClass dataClass, String key) {
      portCalls++;
      throw new UnsupportedOperationException("not called");
    }
  }
}
