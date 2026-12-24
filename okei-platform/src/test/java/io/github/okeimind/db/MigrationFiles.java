package io.github.okeimind.db;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Arquivos das duas cadeias de migração, lidos das fontes. A chave é {@code diretório/arquivo}. */
final class MigrationFiles {

  static final List<String> CHAINS = List.of("migration", "keystore");

  private static final Pattern VERSION = Pattern.compile("V(\\d+)__.*\\.sql");

  private MigrationFiles() {}

  private static Path module() {
    return Path.of(System.getProperty("basedir", System.getProperty("user.dir"))).toAbsolutePath();
  }

  static Map<String, byte[]> contents() throws IOException {
    Map<String, byte[]> contents = new TreeMap<>();
    for (String chain : CHAINS) {
      try (Stream<Path> files = Files.list(module().resolve("src/main/resources/db/" + chain))) {
        for (Path file : files.toList()) {
          contents.put(chain + "/" + file.getFileName(), Files.readAllBytes(file));
        }
      }
    }
    return contents;
  }

  /** Texto de cada migração, sem os comentários de linha. */
  static Map<String, String> statements() throws IOException {
    Map<String, String> statements = new TreeMap<>();
    contents().forEach((file, content) -> statements.put(file, withoutComments(content)));
    return statements;
  }

  /** Isca de {@code archfixtures}, sem os comentários de linha. */
  static String bait(String path) throws IOException {
    return withoutComments(
        Files.readAllBytes(module().resolve("src/test/resources/archfixtures/" + path)));
  }

  static int version(String file) {
    Matcher matcher = VERSION.matcher(file.substring(file.indexOf('/') + 1));
    if (!matcher.matches()) {
      throw new IllegalArgumentException("not a versioned migration: " + file);
    }
    return Integer.parseInt(matcher.group(1));
  }

  private static String withoutComments(byte[] content) {
    return new String(content, StandardCharsets.UTF_8).replaceAll("--[^\\n]*", "");
  }
}
