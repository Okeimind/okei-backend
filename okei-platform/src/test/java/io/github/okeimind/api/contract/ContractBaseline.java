package io.github.okeimind.api.contract;

import io.github.okeimind.CappedCommand;
import io.github.okeimind.CappedCommand.Result;
import java.io.IOException;
import java.io.UncheckedIOException;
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
        output(
                git(
                    repository,
                    "rev-parse",
                    "--verify",
                    "--quiet",
                    "--end-of-options",
                    reference + "^{commit}"))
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

  /**
   * O arquivo no commit, ou vazio se o commit não o tem. O {@code ls-tree} lista o que existe e
   * termina bem sem escrever nada quando o arquivo falta; qualquer outro fim é erro. O {@code
   * rev-parse} não serve aqui: ele termina com 1 para o arquivo ausente e também para o commit
   * ausente e para a árvore que não dá para ler, e o contrato passaria por primeiro.
   */
  private static Optional<String> file(Path repository, String commit, String path) {
    Result listed = git(repository, "ls-tree", "--full-tree", "--object-only", commit, "--", path);
    String blob =
        output(listed)
            .map(String::strip)
            .orElseThrow(() -> unreadable(path, commit, listed.exitCode()));
    if (blob.isEmpty()) {
      return Optional.empty();
    }
    Result content = git(repository, "cat-file", "blob", blob);
    return Optional.of(
        output(content).orElseThrow(() -> unreadable(path, commit, content.exitCode())));
  }

  private static IllegalStateException unreadable(String path, String commit, int exitCode) {
    return new IllegalStateException(
        "cannot read " + path + " of " + commit + ": git exited with " + exitCode);
  }

  private static Optional<String> output(Result result) {
    return result.exitCode() == 0 ? Optional.of(result.output()) : Optional.empty();
  }

  /**
   * Roda o git sem a saída de erro. O {@link CappedCommand} junta o erro à saída, e um aviso do git
   * entraria no contrato lido; por isso o shell o descarta antes.
   */
  private static Result git(Path repository, String... arguments) {
    List<String> command =
        new ArrayList<>(
            List.of("sh", "-c", "exec git \"$@\" 2>/dev/null", "git", "-C", repository.toString()));
    command.addAll(List.of(arguments));
    ProcessBuilder builder = new ProcessBuilder(command);
    builder.environment().keySet().removeIf(name -> name.startsWith("GIT_"));
    try {
      return CappedCommand.run(builder);
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while running git", interrupted);
    } catch (RuntimeException error) {
      throw error;
    } catch (Exception error) {
      throw new IllegalStateException("git did not run", error);
    }
  }
}
