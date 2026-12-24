package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import io.github.okeimind.sealing.signer.adapters.kms.LocalPfxKeyAdapter;
import java.io.File;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * O {@code SealSignerMain} como processo de verdade, no modo local, com o diretório de trabalho, o
 * {@code java.io.tmpdir}, a saída padrão e a de erro dentro do diretório do teste. Depois da
 * subida, de várias assinaturas e de cada caminho de falha, nenhum arquivo e nenhuma saída traz a
 * chave, o PKCS#12, a senha, a chave de dados nem o conteúdo recusado.
 */
class KeyCustodyScanIT {

  private static final Pattern READY = Pattern.compile("event=signer_ready .*port=([0-9]+)");

  /** O que o processo alcança. O material do teste fica fora daqui. */
  @TempDir Path process;

  @TempDir Path materialDirectory;

  private final List<Process> started = new ArrayList<>();
  private SignerRig rig;
  private SealMaterial material;
  private Path masterKey;

  @BeforeEach
  void prepare() throws Exception {
    rig = new SignerRig(SealEnvironment.PRODUCTION, materialDirectory);
    masterKey = newMasterKey("a");
    LocalPfxKeyAdapter kms = LocalPfxKeyAdapter.fromFile(masterKey);
    byte[][] dataKey = new byte[1][];
    byte[] content =
        PfxPackage.build(
            SealEnvironment.PRODUCTION,
            rig.material.pkcs12(),
            rig.material.password(),
            (key, context) -> {
              dataKey[0] = key.clone();
              return kms.wrapDataKey(key, context);
            });
    rig.file("okei.signer.pfx-package-file", "process-seal.pkg", content);
    rig.material.kms().clearDataKey = dataKey[0];
    material = rig.material;
    rig.properties.put("okei.signer.kms.adapter", "local");
    rig.properties.put("okei.signer.log.adapter", "local");
    rig.properties.put("okei.signer.kms.local.master-key-file", masterKey.toString());
    rig.properties.put(
        "okei.signer.log.local.directory",
        Files.createDirectories(process.resolve("log")).toString());
    rig.properties.put("okei.signer.read-timeout-ms", "2000");
    Files.createDirectories(process.resolve("tmp"));
    Files.createDirectories(process.resolve("work"));
  }

  private Path newMasterKey(String name) throws IOException {
    Path directory =
        Files.createDirectories(materialDirectory.resolve(name + "/.okei-local/signer-kms"));
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    Path file = Files.write(directory.resolve("master.key"), key);
    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    return file;
  }

  @AfterEach
  void stop() throws InterruptedException {
    for (Process running : started) {
      running.destroy();
      if (!running.waitFor(10, TimeUnit.SECONDS)) {
        running.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
      }
    }
  }

  private Process launch(String output) throws IOException {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add("-Djava.io.tmpdir=" + process.resolve("tmp"));
    rig.properties.forEach((name, value) -> command.add("-D" + name + "=" + value));
    String runtime =
        Files.readString(Path.of(System.getProperty("okei.runtime-classpath-file"))).strip();
    command.add("-cp");
    command.add(System.getProperty("okei.output-directory") + File.pathSeparator + runtime);
    command.add("io.github.okeimind.sealing.signer.SealSignerMain");
    ProcessBuilder builder =
        new ProcessBuilder(command).directory(process.resolve("work").toFile());
    builder.environment().keySet().removeIf(name -> name.startsWith("OKEI_"));
    builder.redirectOutput(process.resolve(output + ".out").toFile());
    builder.redirectError(process.resolve(output + ".err").toFile());
    Process launched = builder.start();
    started.add(launched);
    return launched;
  }

  private String output(String name) throws IOException {
    return Files.readString(process.resolve(name + ".out"), StandardCharsets.UTF_8)
        + Files.readString(process.resolve(name + ".err"), StandardCharsets.UTF_8);
  }

  private int awaitPort(Process running, String name) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < end && running.isAlive()) {
      Matcher ready = READY.matcher(output(name));
      if (ready.find()) {
        return Integer.parseInt(ready.group(1));
      }
      Thread.sleep(50);
    }
    throw new AssertionError("the process is not ready: " + output(name));
  }

  private void awaitOutput(String name, String fragment) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (!output(name).contains(fragment)) {
      if (System.nanoTime() > end) {
        throw new AssertionError("no " + fragment + " in: " + output(name));
      }
      Thread.sleep(50);
    }
  }

  @Test
  void noFileAndNoOutputHasTheKeyNorTheRefusedContent() throws Exception {
    Process running = launch("service");
    int port = awaitPort(running, "service");
    var seal = SignerRig.clientContext(rig.sealClient());

    for (int i = 0; i < 5; i++) {
      assertThat(SignResponseCodec.decode(SignerRig.exchange(port, seal, rig.message())).result())
          .isEqualTo(SignResult.SIGNED);
    }
    byte[] pdf = new byte[1 << 16];
    byte[] header = "%PDF-1.7 pedido-recusado".getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(header, 0, pdf, 0, header.length);
    SignerRig.exchange(port, seal, pdf);
    awaitOutput("service", "reason=MALFORMED_REQUEST");
    try {
      SignerRig.exchange(port, SignerRig.clientContext(null), pdf);
    } catch (IOException e) {
      // Recusado no handshake.
    }
    try (Socket plain = new Socket("127.0.0.1", port)) {
      plain.setSoTimeout(10_000);
      plain.getOutputStream().write(header);
      SignerRig.drain(plain);
    }
    awaitOutput("service", "reason=TLS_REFUSED");

    // O registro para de aceitar escrita: o prefixo vira um arquivo.
    Path log = process.resolve("log");
    Files.move(log, process.resolve("log-before"));
    Files.write(log, new byte[0]);
    assertThat(SignResponseCodec.decode(SignerRig.exchange(port, seal, rig.message())).result())
        .isEqualTo(SignResult.UNAVAILABLE);
    awaitOutput("service", "reason=LOG_WRITE_FAILED");
    scan("service");

    running.destroy();
    assertThat(running.waitFor(20, TimeUnit.SECONDS)).isTrue();
    assertThat(output("service")).contains("event=signature_issued", "document_id=", "job_id=");

    // O KMS falha: outra chave mestra não abre o pacote, e o processo não sobe.
    rig.properties.put("okei.signer.kms.local.master-key-file", newMasterKey("b").toString());
    Process refused = launch("refused");
    assertThat(refused.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(refused.exitValue()).isEqualTo(1);
    assertThat(output("refused"))
        .contains("Refusing to start: the KMS did not unwrap the PFX data key")
        .doesNotContain("signer_ready");
    scan("refused");
  }

  private void scan(String name) throws Exception {
    List<byte[]> secrets = Canary.byteForms(material);
    int files = 0;
    try (Stream<Path> paths = Files.walk(process)) {
      for (Path file : paths.filter(Files::isRegularFile).toList()) {
        files++;
        byte[] content = Files.readAllBytes(file);
        for (byte[] secret : secrets) {
          assertThat(PfxPackageTest.indexOf(content, secret)).as(file.toString()).isNegative();
        }
        for (String secret : Canary.textForms(material)) {
          assertThat(new String(content, StandardCharsets.ISO_8859_1))
              .as(file.toString())
              .doesNotContainIgnoringCase(secret);
        }
      }
    }
    // A varredura leu as saídas e os objetos do registro.
    assertThat(files).isGreaterThanOrEqualTo(7);
    assertThat(output(name))
        .doesNotContain("%PDF", "pedido-recusado", "process-seal.pkg", "Exception", "\tat ")
        .doesNotContain(materialDirectory.toString());
  }

  /** Controle da varredura: as formas procuradas são achadas quando estão num arquivo. */
  @Test
  void theScanFindsAPlantedSecret() throws Exception {
    byte[] pkcs8 = material.issued().keys().getPrivate().getEncoded();

    assertThat(Canary.byteForms(material))
        .anyMatch(secret -> PfxPackageTest.indexOf(pkcs8, secret) >= 0)
        .anyMatch(secret -> PfxPackageTest.indexOf(material.pkcs12(), secret) >= 0);
    String base64 = java.util.Base64.getEncoder().encodeToString(pkcs8);
    assertThat(Canary.textForms(material)).anyMatch(base64::contains);
  }
}
