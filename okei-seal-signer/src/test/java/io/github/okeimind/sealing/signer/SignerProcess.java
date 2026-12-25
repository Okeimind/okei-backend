package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.signer.adapters.kms.LocalPfxKeyAdapter;
import java.io.File;
import java.io.IOException;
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

/**
 * O assinante como processo à parte, no modo local, com os adaptadores locais. O diretório de
 * trabalho, o {@code java.io.tmpdir}, o registro e as duas saídas ficam em {@code reachable}; o
 * material do teste fica fora dele.
 */
final class SignerProcess implements AutoCloseable {

  static final String MAIN = "io.github.okeimind.sealing.signer.SealSignerMain";

  private static final Pattern READY = Pattern.compile("event=signer_ready .*port=([0-9]+)");

  final SignerRig rig;
  final Path reachable;

  /** Teto de descritores do processo; zero não muda o do sistema. */
  int descriptors;

  final List<String> jvmOptions = new ArrayList<>();

  private final Path materialDirectory;
  private final List<Process> started = new ArrayList<>();

  SignerProcess(Path reachable, Path materialDirectory) throws IOException {
    this.reachable = reachable;
    this.materialDirectory = materialDirectory;
    this.rig = new SignerRig(SealEnvironment.PRODUCTION, materialDirectory);
    Path masterKey = newMasterKey("a");
    LocalPfxKeyAdapter kms = LocalPfxKeyAdapter.fromFile(masterKey);
    byte[] content =
        PfxPackage.assemble(
            SealEnvironment.PRODUCTION,
            rig.material.issued().serial(),
            rig.material.pkcs12(),
            rig.material.password(),
            (key, context) -> {
              rig.material.kms().clearDataKey = key.clone();
              return kms.wrapDataKey(key, context);
            });
    rig.file("okei.signer.pfx-package-file", "process-seal.pkg", content);
    rig.properties.put("okei.signer.kms.adapter", "local");
    rig.properties.put("okei.signer.log.adapter", "local");
    rig.properties.put("okei.signer.kms.local.master-key-file", masterKey.toString());
    rig.properties.put(
        "okei.signer.log.local.directory",
        Files.createDirectories(reachable.resolve("log")).toString());
    Files.createDirectories(reachable.resolve("tmp"));
    Files.createDirectories(reachable.resolve("work"));
  }

  Path newMasterKey(String name) throws IOException {
    Path directory =
        Files.createDirectories(materialDirectory.resolve(name + "/.okei-local/signer-kms"));
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    Path file = Files.write(directory.resolve("master.key"), key);
    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    return file;
  }

  /** Sobe {@code main} com o classpath de runtime do módulo e as entradas a mais dadas. */
  Process launch(String output, String main, String... classpath) throws IOException {
    List<String> command = new ArrayList<>();
    if (descriptors > 0) {
      // O exec mantém o PID, e o teto vale para o processo que fica no lugar do sh.
      command.addAll(
          List.of("/bin/sh", "-c", "ulimit -n " + descriptors + " && exec \"$@\"", "sh"));
    }
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.addAll(jvmOptions);
    command.add("-Djava.io.tmpdir=" + reachable.resolve("tmp"));
    rig.properties.forEach((name, value) -> command.add("-D" + name + "=" + value));
    List<String> entries = new ArrayList<>(List.of(classpath));
    entries.add(System.getProperty("okei.output-directory"));
    entries.add(
        Files.readString(Path.of(System.getProperty("okei.runtime-classpath-file"))).strip());
    command.add("-cp");
    command.add(String.join(File.pathSeparator, entries));
    command.add(main);
    ProcessBuilder builder =
        new ProcessBuilder(command).directory(reachable.resolve("work").toFile());
    builder.environment().keySet().removeIf(name -> name.startsWith("OKEI_"));
    builder.redirectOutput(reachable.resolve(output + ".out").toFile());
    builder.redirectError(reachable.resolve(output + ".err").toFile());
    Process launched = builder.start();
    started.add(launched);
    return launched;
  }

  String output(String name) throws IOException {
    return Files.readString(reachable.resolve(name + ".out"), StandardCharsets.UTF_8)
        + Files.readString(reachable.resolve(name + ".err"), StandardCharsets.UTF_8);
  }

  int awaitPort(Process running, String name) throws Exception {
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

  void awaitOutput(String name, String fragment) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (!output(name).contains(fragment)) {
      if (System.nanoTime() > end) {
        throw new AssertionError("no " + fragment + " in: " + output(name));
      }
      Thread.sleep(50);
    }
  }

  @Override
  public void close() throws InterruptedException {
    for (Process running : started) {
      running.destroy();
      if (!running.waitFor(10, TimeUnit.SECONDS)) {
        running.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
      }
    }
  }
}
