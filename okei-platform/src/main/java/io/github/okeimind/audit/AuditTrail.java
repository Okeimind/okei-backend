package io.github.okeimind.audit;

import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Trilha encadeada: cria a cabeça de uma cadeia e acrescenta eventos a ela.
 *
 * <p>Os dois métodos rodam na transação de negócio de quem chama, já aberta pelo {@code
 * TenantContext}. Sem transação ativa, falham com {@link AuditOutsideTransactionException} antes de
 * qualquer SQL. O ambiente, a organização e a conta vêm do contexto de tenant e da cabeça; o ator
 * vem do {@link ActorContext}. Nenhum método recebe ator nem {@code on_behalf_of}.
 */
public interface AuditTrail {

  /**
   * Cria a cabeça vazia do escopo no ambiente do contexto de tenant, com {@code seq} 0. É chamado
   * por quem cria o envelope, a conta ou a organização, na mesma transação.
   *
   * <ul>
   *   <li>{@code envelope}: contexto de uma conta, que é a conta do envelope;
   *   <li>{@code account}: contexto da própria conta ou da organização dela;
   *   <li>{@code organization}: contexto {@code org} da própria organização.
   * </ul>
   *
   * @throws AuditRejectedException com {@link AuditRejectedException.Reason#SCOPE_MISMATCH} quando
   *     o escopo não combina com o contexto, ou {@link AuditRejectedException.Reason#CHAIN_EXISTS}
   */
  void startChain(AuditScope scope);

  /**
   * Acrescenta um evento ao escopo: trava a cabeça, grava o evento com o próximo {@code seq} e o
   * hash do anterior e avança a cabeça. O instante vem do {@code Clock}, lido depois da trava.
   *
   * @param type tipo do evento, como {@code envelope.created}
   * @param data dados do evento, nos tipos aceitos pela JCS do {@code shared}
   * @return o escopo, o {@code seq}, o hash e o tipo gravados
   * @throws AuditRejectedException sem ator declarado, com o ator plataforma fora dos tipos
   *     automáticos, com evento inválido, sem a cabeça visível no contexto ou com a recusa do banco
   */
  AppendedEvent append(AuditScope scope, String type, Map<String, ? extends @Nullable Object> data);
}
