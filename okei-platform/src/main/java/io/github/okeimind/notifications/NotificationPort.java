package io.github.okeimind.notifications;

import java.time.Duration;

/**
 * Envio de mensagens por um canal. Cada adaptador atende a um canal só.
 *
 * <p>A chamada sai para fora do processo: quem envia o faz sem transação aberta e sem conexão do
 * banco. Nenhuma exceção da porta carrega o destino, o código, o texto da mensagem ou o que o
 * provedor respondeu.
 */
public interface NotificationPort {

  NotificationChannel channel();

  NotificationProvider provider();

  /**
   * Tempo de um envio para a conta do lease: a soma dos prazos do cliente que o adaptador usa. Só é
   * um teto quando o cliente tem prazo total; com prazo por leitura, uma resposta lenta passa dela.
   */
  Duration deadline();

  /**
   * Entrega a mensagem ao provedor.
   *
   * @throws NotificationRejectedException se a mensagem foi recusada; repetir não adianta
   * @throws NotificationUnavailableException se não houve resposta que decida; repetir pode
   *     adiantar
   */
  Accepted send(NotificationRequest request);
}
