package archfixtures.transaction.envelopes;

import archfixtures.transaction.audit.AuditLog;
import org.springframework.transaction.annotation.Transactional;

/**
 * Isca: {@code send}, sem transação, chama {@code prepare} pela própria instância, que chama {@code
 * record}, o método {@code @Transactional} que faz o {@code append}. Nenhuma das chamadas passa
 * pelo proxy, e o {@code append} roda sem transação.
 */
public class TwoLevelSelfInvokingCaller {

  private final AuditLog auditLog = new AuditLog();

  public void send() {
    prepare("sent");
  }

  void prepare(String event) {
    record(event);
  }

  @Transactional
  public void record(String event) {
    auditLog.append(event);
  }
}
