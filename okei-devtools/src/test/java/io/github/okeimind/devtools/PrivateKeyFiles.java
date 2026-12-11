package io.github.okeimind.devtools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Procura arquivos de chave privada num repositório.
 *
 * <p>A fonte é {@code git ls-files}. Fora de um checkout git, ou sem o git instalado, a busca cai
 * para a árvore de arquivos, sem {@code .git/}, {@code .okei-local/} e diretórios {@code target/}.
 * Arquivos {@code .p12}, {@code .pfx} e {@code .key} sempre contam; {@code .pem} conta quando tem o
 * marcador {@code PRIVATE KEY}.
 */
final class PrivateKeyFiles {

  static final String PRIVATE_KEY_MARKER = "PRIVATE KEY";

  private static final Set<String> ALWAYS_PRIVATE = Set.of(".p12", ".pfx", ".key");
  private static final Set<String> SKIPPED_DIRECTORIES = Set.of(".git", ".okei-local", "target");

  enum Source {
    GIT,
    FILE_TREE
  }

  record Scan(Source source, List<String> privateKeyFiles) {}

  private PrivateKeyFiles() {}

  static Scan scan(Path root) throws IOException, InterruptedException {
    List<String> tracked = gitLsFiles(root);
    Source source = tracked == null ? Source.FILE_TREE : Source.GIT;
    List<String> candidates = tracked == null ? walk(root) : tracked;
    List<String> found = new ArrayList<>();
    for (String relative : candidates) {
      if (holdsPrivateKey(root.resolve(relative))) {
        found.add(relative);
      }
    }
    return new Scan(source, found);
  }

  static boolean holdsPrivateKey(Path file) throws IOException {
    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
    if (ALWAYS_PRIVATE.stream().anyMatch(name::endsWith)) {
      return true;
    }
    if (name.endsWith(".pem") && Files.isRegularFile(file)) {
      return new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)
          .contains(PRIVATE_KEY_MARKER);
    }
    return false;
  }

  /** Arquivos do índice do git, ou {@code null} fora de um checkout ou sem o git. */
  private static @Nullable List<String> gitLsFiles(Path root)
      throws IOException, InterruptedException {
    Process process;
    try {
      process =
          new ProcessBuilder("git", "-C", root.toString(), "ls-files", "-z")
              .redirectError(ProcessBuilder.Redirect.DISCARD)
              .start();
    } catch (IOException e) {
      return null;
    }
    byte[] output = process.getInputStream().readAllBytes();
    if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
      process.destroyForcibly();
      return null;
    }
    List<String> files = new ArrayList<>();
    for (String entry : new String(output, StandardCharsets.UTF_8).split("\0")) {
      if (!entry.isEmpty()) {
        files.add(entry);
      }
    }
    return files;
  }

  private static List<String> walk(Path root) throws IOException {
    try (Stream<Path> paths = Files.walk(root)) {
      return paths
          .filter(Files::isRegularFile)
          .map(root::relativize)
          .filter(relative -> {
            for (Path part : relative) {
              if (SKIPPED_DIRECTORIES.contains(part.toString())) {
                return false;
              }
            }
            return true;
          })
          .map(Path::toString)
          .toList();
    }
  }

  /** Raiz do repositório: o primeiro diretório acima do módulo cujo pom.xml lista o módulo. */
  static Path repositoryRoot() throws IOException {
    Path dir =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir"))).toAbsolutePath();
    for (Path current = dir; current != null; current = current.getParent()) {
      Path pom = current.resolve("pom.xml");
      if (Files.isRegularFile(pom)
          && Files.readString(pom).contains("<module>okei-devtools</module>")) {
        return current;
      }
    }
    throw new IllegalStateException("parent pom.xml not found above " + dir);
  }
}
