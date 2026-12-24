package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.ops.cli.CommandLine.Invocation;
import io.github.okeimind.ops.cli.CommandLine.UsageException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Leitura dos argumentos, antes de a ferramenta subir: cada recusa nomeia a opção e nunca o valor.
 */
class CommandLineTest {

  private static final String ID = "0190a1b2-c3d4-7e5f-8a6b-1c2d3e4f5a6b";

  @Test
  void readsTheCommandTheOptionsAndTheFlag() throws UsageException {
    Invocation invocation =
        CommandLine.parse(new String[] {"register-operator", "--bootstrap", "--name", "Primeira"});

    assertThat(invocation.command()).isEqualTo("register-operator");
    assertThat(invocation.option("name")).isEqualTo("Primeira");
    assertThat(invocation.flag("bootstrap")).isTrue();
    assertThat(invocation.option("operator")).isNull();
    assertThat(invocation.toString()).doesNotContain("Primeira");
  }

  @Test
  void operatorArgumentIsOnlyReadNotChecked() throws UsageException {
    Invocation invocation =
        CommandLine.parse(
            new String[] {
              "create-organization",
              "--environment",
              "sandbox",
              "--name",
              "Org",
              "--operator",
              "operadora"
            });

    assertThat(invocation.option("operator")).isEqualTo("operadora");
  }

  @Test
  void eachInvalidArgumentIsRefusedNamingTheOptionAndNeverTheValue() {
    String canary = "canario-" + UUID.randomUUID();
    String tooLong = "x".repeat(201);
    String[][] cases = {
      {},
      {"drop-everything"},
      {"create-organization", "--environment", "staging", "--name", canary},
      {"create-organization", "--environment", "production", "--name", ""},
      {"create-organization", "--environment", "production", "--name", "   "},
      {"create-organization", "--environment", "production", "--name", tooLong},
      {"create-organization", "--name", canary},
      {"create-organization", "--environment", "production", "--name", canary, "--name", "b"},
      {"create-organization", "--environment", "production", "--name", canary, "--" + canary, "x"},
      {"create-organization", "--environment", "production", "--name"},
      {"create-organization", canary},
      {"issue-organization-credential", "--organization", canary, "--environment", "sandbox"},
      {"deactivate-operator", "--target", ID + "0"},
      {"register-operator", "--bootstrap", "--name", canary, "--operator", ID},
      {"register-operator", "--bootstrap", "--bootstrap", "--name", canary}
    };
    String[] messages = {
      "missing_command",
      "unknown_command",
      "invalid_value --environment",
      "invalid_value --name",
      "invalid_value --name",
      "invalid_value --name",
      "missing_option --environment",
      "repeated_option --name",
      "unknown_option",
      "missing_value --name",
      "unexpected_argument",
      "invalid_value --organization",
      "invalid_value --target",
      "bootstrap_without_operator --operator",
      "repeated_option --bootstrap"
    };
    for (int i = 0; i < cases.length; i++) {
      String[] args = cases[i];
      assertThatThrownBy(() -> CommandLine.parse(args))
          .as(String.join(" ", args))
          .isInstanceOf(UsageException.class)
          .hasMessage(messages[i])
          .hasMessageNotContaining(canary);
    }
  }

  /**
   * Nome com caractere de controle, de formatação ou invisível é recusado, na organização e no
   * operador: sequência de terminal, quebra de linha, controle sozinho, espaço de largura zero,
   * marca de direção, caractere nulo, surrogate solto, separador de linha e nome só de espaços não
   * separáveis.
   */
  @Test
  void nameWithControlFormatOrOnlyInvisibleCharactersIsRefused() {
    List<String> names =
        List.of(
            "a\u001b[31mvermelho\u001b[0m",
            "linha\nChave: ak_live_falsa",
            "\u0001",
            "\u200b",
            "\u202eabc",
            "a\u0000b",
            "\ud800",
            "a\u2028b",
            "\u00a0\u00a0",
            "tab\tnome",
            "\u0301",
            "\ufe0f",
            "\u034f",
            "\u3164",
            "\uffa0",
            "\u115f",
            "\u2800",
            "\u2800\u0301",
            "Org\ue000",
            "Org\u0378",
            "\ud83f\udffe");
    for (String name : names) {
      assertThatThrownBy(() ->
              CommandLine.parse(
                  new String[] {
                    "create-organization", "--environment", "production", "--name", name
                  }))
          .as(escape(name))
          .hasMessage("invalid_value --name");
      assertThatThrownBy(() ->
              CommandLine.parse(new String[] {"register-operator", "--bootstrap", "--name", name}))
          .as(escape(name))
          .hasMessage("invalid_value --name");
    }
  }

  @Test
  void nameWithAccentsSpacesAndSymbolsIsAccepted() throws UsageException {
    for (String name :
        List.of(
            "Organização São João",
            "Ana-Maria d'Ávila",
            "Org & Cia. (filial 2)",
            "Joa\u0303o",
            "株式会社",
            "Loja \ud83c\udf55")) {
      assertThat(
              CommandLine.parse(
                      new String[] {
                        "create-organization", "--environment", "sandbox", "--name", name
                      })
                  .option("name"))
          .isEqualTo(name);
    }
  }

  private static String escape(String value) {
    StringBuilder text = new StringBuilder();
    value
        .codePoints()
        .forEach(c ->
            text.append(
                c < 32 || c > 126 ? String.format("\\u%04x", c) : String.valueOf((char) c)));
    return text.toString();
  }

  @Test
  void nameOfExactlyTwoHundredCharactersCountedAsCodePointsIsAccepted() throws UsageException {
    String name = "😀".repeat(200);

    Invocation invocation =
        CommandLine.parse(
            new String[] {"create-organization", "--environment", "production", "--name", name});

    assertThat(invocation.option("name")).isEqualTo(name);
  }
}
