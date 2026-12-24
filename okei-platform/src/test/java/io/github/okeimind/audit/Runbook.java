package io.github.okeimind.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** O runbook de restauração depois do expurgo, com os blocos de código de cada passo. */
record Runbook(String text) {

  static final String PATH = "docs/runbooks/restauracao-pos-expurgo.md";

  private static final Pattern BLOCK = Pattern.compile("(?ms)^```(\\w+)\\n(.*?)^```$");

  /** Raiz do repositório, também com os testes rodando no diretório do módulo. */
  static Path root() {
    return Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
        .toAbsolutePath()
        .getParent();
  }

  static Runbook read() {
    try {
      return new Runbook(Files.readString(root().resolve(PATH), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Texto do passo, do título dele até a próxima seção. */
  String step(int number) {
    int start = text.indexOf("\n## Passo " + number + ": ");
    assertThat(start).as("passo " + number).isNotNegative();
    int end = text.indexOf("\n## ", start + 4);
    return end < 0 ? text.substring(start) : text.substring(start, end);
  }

  List<String> sql(int step) {
    return blocks(step(step), "sql");
  }

  List<String> shell(int step) {
    return blocks(step(step), "sh");
  }

  List<String> java() {
    return blocks(text, "java");
  }

  private static List<String> blocks(String text, String language) {
    List<String> blocks = new ArrayList<>();
    Matcher block = BLOCK.matcher(text);
    while (block.find()) {
      if (block.group(1).equals(language)) {
        blocks.add(block.group(2));
      }
    }
    return blocks;
  }
}
