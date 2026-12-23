package io.github.okeimind.webhooks;

import io.github.okeimind.audit.AppendedEvent;

/**
 * Escritor único do outbox: grava o evento de webhook que a trilha acabou de gravar, na mesma
 * transação de negócio de quem chama.
 *
 * <p>Sem transação ativa, falha com {@link OutboxOutsideTransactionException} antes de qualquer
 * SQL. O tenant vem do contexto de tenant da transação, o envelope e o {@code sequence} vêm do
 * resultado do {@code append}, o {@code event_id} vem do gerador de UUIDv7 do kernel e o {@code
 * created_at} do {@code Clock}. Nenhum método recebe tenant, envelope, sequência nem id.
 *
 * <p>Todo evento cujo tipo o catálogo da trilha marca como de webhook é gravado, sem consulta a
 * endpoint nem a inscrição. Tipo sem a marca, evento fora do escopo de envelope e payload fora da
 * lista do tipo são recusados com {@link OutboxRejectedException} antes de gravar.
 */
public interface OutboxWriter {

  /**
   * Grava o evento no outbox.
   *
   * @param appended o retorno do {@code append} da trilha, na mesma transação
   * @param payload os campos do tipo, só ids e valores já mascarados
   * @return o evento gravado
   */
  OutboxEvent outbox(AppendedEvent appended, OutboxPayload payload);
}
