package io.github.okeimind.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave do outbox que precisam continuar nos guias: {@code docs/dev/outbox.md}, a seção do
 * outbox e a linha de estatísticas em {@code docs/dev/tenant-isolation.md} e o README. Confere os
 * termos na seção certa, sem fixar a frase. A lista de tipos e de campos é fixa aqui.
 */
class OutboxDocsTest {

  private static final Map<String, List<String>> TYPES =
      Map.of(
          "envelope.created", List.of("status", "in_progress"),
          "signer.viewed", List.of("signer_id", "viewed"),
          "otp.sent", List.of("signer_id", "channel", "masked_destination"),
          "signer.signed", List.of("signer_id", "signed"),
          "signer.refused", List.of("signer_id", "refused"),
          "envelope.canceled", List.of("canceled"),
          "envelope.expired", List.of("expired"),
          "envelope.completed", List.of("completed"));

  private static String outbox;
  private static String tenantIsolation;
  private static String readme;

  @BeforeAll
  static void readGuides() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    outbox = Files.readString(root.resolve("docs/dev/outbox.md"), StandardCharsets.UTF_8);
    tenantIsolation =
        Files.readString(root.resolve("docs/dev/tenant-isolation.md"), StandardCharsets.UTF_8);
    readme = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8);
  }

  /** Texto da seção {@code ## heading} até a próxima seção de mesmo nível. */
  private static String section(String document, String heading) {
    int start = document.indexOf("\n## " + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    int end = document.indexOf("\n## ", start + 4);
    return end < 0 ? document.substring(start) : document.substring(start, end);
  }

  @Test
  void tableDescribesTheKeysTheTrioAndTheGrants() {
    assertThat(section(outbox, "Tabela"))
        .contains("V19__outbox_event.sql", "outbox_event")
        .contains("`event_id`", "`envelope_id`", "`sequence`", "`payload`", "`dispatched_at`")
        .contains("`(envelope_id, sequence)` é única")
        .contains("envelope (id, account_id, organization_id, environment)")
        .contains("`SET STATISTICS 0`")
        .contains("4096 bytes")
        .contains("`app_api`", "`app_worker`", "`app_seal`", "`app_validator`")
        .contains("Nenhum papel de runtime tem `UPDATE`, `DELETE` nem `TRUNCATE`");
  }

  @Test
  void writerTakesTheAppendResultAndRunsInTheCallersTransaction() {
    String writer = section(outbox, "Escritor");
    assertThat(writer)
        .contains("`OutboxWriter`", "retorno do `append`", "`seq`")
        .contains("`OutboxOutsideTransactionException`", "propagation = MANDATORY")
        .contains("trilha, depois outbox")
        .contains("`UuidV7Generator`", "`Clock`")
        .contains("sem consulta a endpoint nem a inscrição");
    for (Map.Entry<String, List<String>> type : TYPES.entrySet()) {
      assertThat(writer).contains("`" + type.getKey() + "`");
      for (String term : type.getValue()) {
        assertThat(writer).as(type.getKey()).contains(term);
      }
    }
    assertThat(writer)
        .contains(
            "`NOT_WEBHOOK_TYPE`",
            "`NOT_ENVELOPE_SCOPE`",
            "`SCOPE_MISMATCH`",
            "`UNKNOWN_FIELD`",
            "`MISSING_FIELD`",
            "`INVALID_FIELD`",
            "`WRITE_FAILED`");
  }

  @Test
  void payloadSequenceRetentionAndConferenceAreDescribed() {
    assertThat(section(outbox, "O que o payload carrega"))
        .contains("só ids, status, canal e destino mascarado")
        .contains("nunca leva nome de signatário");
    assertThat(section(outbox, "`sequence` e `event_id`"))
        .contains("lacunas")
        .contains("deduplicação")
        .contains("não autentica nada");
    assertThat(section(outbox, "Retenção")).contains("30 dias").contains("ainda não existe");
    assertThat(section(outbox, "Conferência entre trilha e outbox"))
        .contains("exatamente uma linha de outbox")
        .contains("audit_event", "outbox_event");
  }

  @Test
  void tenantIsolationAndReadmeListTheTable() {
    assertThat(section(tenantIsolation, "Outbox"))
        .contains("V19__outbox_event.sql", "`outbox_event`", "docs/dev/outbox.md");
    assertThat(section(tenantIsolation, "Estatísticas do planejador"))
        .contains("`outbox_event.payload`");
    assertThat(readme)
        .contains("V19__outbox_event.sql", "`outbox_event`", "`OutboxWriter`", "docs/dev/outbox.md")
        .contains("| Outbox sem endpoint |", "| Payload do outbox |", "| Repositório do outbox |");
  }
}
