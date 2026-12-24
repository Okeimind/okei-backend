package io.github.okeimind.api.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Repositório git temporário com o contrato e o changelog reais num commit da {@code main}. O git
 * roda sem a configuração da máquina, sem hooks e com uma identidade só dele.
 */
final class ContractRepository {

  private final Path dir;

  private ContractRepository(Path dir) {
    this.dir = dir;
  }

  static ContractRepository create(Path dir) throws Exception {
    ContractRepository repository = empty(dir);
    repository.write(OpenApiContract.LOCATION, OpenApiContract.load().text());
    repository.write(Changelog.LOCATION, realChangelog());
    repository.commit();
    return repository;
  }

  /** Só com um arquivo que não é do contrato, como antes de ele existir. */
  static ContractRepository empty(Path dir) throws Exception {
    ContractRepository repository = new ContractRepository(dir);
    repository.git("init", "-q", "-b", "main");
    repository.write("README.md", "teste\n");
    repository.commit();
    return repository;
  }

  /** Um repositório que já existe, como um clone. */
  static ContractRepository at(Path dir) {
    return new ContractRepository(dir);
  }

  static String realChangelog() throws IOException {
    return Files.readString(
        OpenApiContract.repositoryRoot().resolve(Changelog.LOCATION), StandardCharsets.UTF_8);
  }

  /** Data da entrada mais recente do changelog real, que uma entrada nova também pode ter. */
  static String latestDate() throws IOException {
    return Changelog.parse(realChangelog()).entries().getFirst().date();
  }

  Path dir() {
    return dir;
  }

  void write(String file, String text) throws IOException {
    Path path = dir.resolve(file);
    Files.createDirectories(path.getParent());
    Files.writeString(path, text, StandardCharsets.UTF_8);
  }

  /** Muda o contrato da árvore de trabalho. JSON também é YAML, e o leitor é o mesmo. */
  void change(Consumer<OpenApiContract> change) throws IOException {
    OpenApiContract contract =
        OpenApiContract.parse(Files.readString(dir.resolve(OpenApiContract.LOCATION)));
    change.accept(contract);
    write(OpenApiContract.LOCATION, contract.root().toPrettyString());
  }

  /** Põe uma entrada em cima das outras, com a data da mais recente. */
  void addEntry(String... lines) throws IOException {
    Path file = dir.resolve(Changelog.LOCATION);
    String text = Files.readString(file, StandardCharsets.UTF_8);
    int first = text.indexOf("\n## ") + 1;
    write(
        Changelog.LOCATION,
        text.substring(0, first)
            + "## "
            + latestDate()
            + "\n\n"
            + String.join("\n", lines)
            + "\n\n"
            + text.substring(first));
  }

  /** Um commit com tudo o que está na árvore; devolve o hash. */
  String commit() throws Exception {
    git("add", "-A");
    git("commit", "-q", "-m", "teste");
    return git("rev-parse", "HEAD").strip();
  }

  ContractHistory against(String reference) {
    return ContractHistory.read(dir, reference);
  }

  String git(String... arguments) throws Exception {
    List<String> command = new ArrayList<>(List.of("git", "-c", "core.hooksPath="));
    command.addAll(List.of(arguments));
    ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile());
    builder.redirectErrorStream(true);
    Map<String, String> env = builder.environment();
    env.keySet().removeIf(name -> name.startsWith("GIT_"));
    env.put("GIT_CONFIG_GLOBAL", dir.resolveSibling("gitconfig-vazio").toString());
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    env.put("GIT_AUTHOR_NAME", "Teste");
    env.put("GIT_AUTHOR_EMAIL", "teste@example.com");
    env.put("GIT_COMMITTER_NAME", "Teste");
    env.put("GIT_COMMITTER_EMAIL", "teste@example.com");
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).as(output).isZero();
    return output;
  }
}
