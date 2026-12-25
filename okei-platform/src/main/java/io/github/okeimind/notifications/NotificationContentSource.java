package io.github.okeimind.notifications;

import io.github.okeimind.ops.Job;

/**
 * Conteúdo de um tipo de mensagem, dado por quem pede o envio. O tratador do envio chama {@link
 * #prepare} na primeira fase do job e {@link #recorded} na terceira, cada uma na transação da fase.
 * Nenhuma das duas chama serviço externo.
 */
public interface NotificationContentSource {

  NotificationType type();

  /** Tentativas de um mesmo envio. Passado o limite, o job falha sem montar outra mensagem. */
  int maxAttempts();

  /**
   * Monta a mensagem. O valor secreto nasce aqui e só existe em memória: a repetição do job chama
   * este método de novo e recebe outro valor.
   */
  PreparedNotification prepare(Job job);

  /**
   * Grava o que acompanha o resultado do envio, na mesma transação da notificação. Não é chamado
   * quando o provedor está indisponível nem quando o job perdeu o lease.
   */
  void recorded(Job job, RecordedNotification notification);
}
