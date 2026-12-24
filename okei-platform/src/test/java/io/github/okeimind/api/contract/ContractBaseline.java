package io.github.okeimind.api.contract;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

/**
 * A versão de referência do contrato e do changelog, lida do commit de uma referência git. Um
 * arquivo de referência na árvore de trabalho seria editado junto com o contrato por quem quer
 * esconder uma quebra; o commit, não.
 *
 * @param commit hash do commit lido
 * @param contract texto do contrato nesse commit, vazio quando ele ainda não existia
 * @param changelog texto do changelog nesse commit, vazio quando ele ainda não existia
 */
record ContractBaseline(String commit, Optional<String> contract, Optional<String> changelog) {

  /** Propriedade com a referência: branch, tag, hash ou referência de remoto. */
  static final String PROPERTY = "okei.contract.baseline-ref";

  static final String DEFAULT_REFERENCE = "main";

  /** A referência configurada. A propriedade em branco fica em branco, e a leitura dela falha. */
  static String reference(Properties properties) {
    return properties.getProperty(PROPERTY, DEFAULT_REFERENCE);
  }

  /** Lê a referência no repositório; a que não aponta um commit é erro, e não ausência. */
  static ContractBaseline read(Path repository, String reference) {
    String commit =
        git(
                repository,
                "rev-parse",
                "--verify",
                "--quiet",
                "--end-of-options",
                reference + "^{commit}")
            .map(String::strip)
            .orElseThrow(() ->
                new IllegalStateException(
                    "the reference '"
                        + reference
                        + "' is not a commit of this repository; fetch it or set -D"
                        + PROPERTY));
    return new ContractBaseline(
        commit,
        file(repository, commit, OpenApiContract.LOCATION),
        file(repository, commit, Changelog.LOCATION));
  }

  private static Optional<String> file(Path repository, String commit, String path) {
    return git(repository, "rev-parse", "--verify", "--quiet", commit + ":" + path)
        .map(String::strip)
        .map(blob ->
            git(repository, "cat-file", "blob", blob)
                .orElseThrow(
                    () -> new IllegalStateException("cannot read " + path + " of " + commit)));
  }

  /** A saída do comando, ou vazio quando ele termina com erro. */
  private static Optional<String> git(Path repository, String... arguments) {
    List<String> command = new ArrayList<>(List.of("git", "-C", repository.toString()));
    command.addAll(List.of(arguments));
    ProcessBuilder builder =
        new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
    builder.environment().keySet().removeIf(name -> name.startsWith("GIT_"));
    try {
      Process process = builder.start();
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      return process.waitFor() == 0 ? Optional.of(output) : Optional.empty();
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while running git", interrupted);
    }
  }
}
