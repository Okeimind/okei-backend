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
          "envelope.created", List.of("status", "in_progress", "external_reference"),
          "signer.viewed", List.of("signer_id", "viewed", "signer_external_reference"),
          "otp.sent",
              List.of("signer_id", "channel", "masked_destination", "signer_external_reference"),
          "signer.signed", List.of("signer_id", "signed", "signer_external_reference"),
          "signer.refused", List.of("signer_id", "refused", "signer_external_reference"),
          "envelope.canceled", List.of("canceled", "external_reference"),
          "envelope.expired", List.of("expired", "external_reference"),
          "envelope.completed", List.of("completed", "external_reference"));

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
        .contains("4096 bytes", "texto do `jsonb` como o PostgreSQL o escreve")
        .contains("`outbox_event_payload_ids_check`", "`outbox_event_has_trail`", "`OB001`")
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
      String line =
          writer
              .lines()
              .filter(candidate -> candidate.startsWith("| `" + type.getKey() + "` |"))
              .findFirst()
              .orElseThrow(() -> new AssertionError("no line for " + type.getKey()));
      for (String term : type.getValue()) {
        assertThat(line).as(type.getKey()).contains(term);
      }
    }
    assertThat(writer).contains("marca a transação de quem chama para desfazer");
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
  void theGuideSeparatesWhatTheWriterChecksFromWhatTheDatabaseChecks() {
    assertThat(section(outbox, "Escritor"))
        .contains("Só o escritor confere a lista dos oito tipos de webhook e a lista de campos")
        .contains("O banco confere o evento de trilha correspondente, os ids do `payload` iguais")
        .contains("o trio de tenant do envelope")
        .contains("não é de webhook, e com campo fora da lista");
  }

  @Test
  void payloadSequenceRetentionAndConferenceAreDescribed() {
    assertThat(section(outbox, "O que o payload carrega"))
        .contains("só ids, status, canal, destino mascarado e as referências do integrador")
        .contains("`external_reference`", "`signer_external_reference`")
        .contains("congelado no momento do evento")
        .contains("O payload que o escritor grava nunca leva nome de signatário");
    assertThat(section(outbox, "`sequence` e `event_id`"))
        .contains("lacunas")
        .contains("deduplicação")
        .contains("não autentica nada");
    assertThat(section(outbox, "Retenção"))
        .contains("ainda não existe")
        .contains("30 dias contados do despacho")
        .contains("nunca despachada não é apagada")
        .contains("alerta")
        .doesNotContain("apaga também");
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
