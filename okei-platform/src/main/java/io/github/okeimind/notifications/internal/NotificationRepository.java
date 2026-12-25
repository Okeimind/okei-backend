package io.github.okeimind.notifications.internal;

import io.github.okeimind.notifications.NotificationProvider;
import io.github.okeimind.notifications.RecordedNotification;
import io.github.okeimind.ops.JobTenant;
import io.github.okeimind.tenancy.TenantScoped;
import java.sql.Timestamp;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

/** Tabela {@code notification}. O papel do worker só insere. */
public class NotificationRepository implements TenantScoped {

  private final JdbcTemplate jdbc;

  public NotificationRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /**
   * Grava a notificação com o resultado do envio.
   *
   * @throws DuplicateMessageException se o identificador da mensagem já está em outra notificação;
   *     a exceção do banco, que o repete, não sai daqui
   */
  void insert(
      JobTenant tenant,
      RecordedNotification notification,
      NotificationProvider provider,
      @Nullable String providerMessageId) {
    boolean duplicate = false;
    try {
      // Com os valores passados direto ao update, o Spring os registra em TRACE.
      jdbc.update(
          "INSERT INTO public.notification (id, organization_id, account_id, environment,"
              + " signer_id, channel, type, masked_destination, status, provider,"
              + " provider_message_id, status_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
          statement -> {
            statement.setObject(1, notification.id());
            statement.setObject(2, tenant.organizationId());
            statement.setObject(3, tenant.accountId());
            statement.setString(4, tenant.environment());
            statement.setObject(5, notification.signerId());
            statement.setString(6, notification.channel().value());
            statement.setString(7, notification.type().value());
            statement.setString(8, notification.maskedDestination());
            statement.setString(9, notification.status().value());
            statement.setString(10, provider.value());
            statement.setString(11, providerMessageId);
            statement.setTimestamp(12, Timestamp.from(notification.statusAt()));
          });
    } catch (DuplicateKeyException e) {
      duplicate = true;
    }
    if (duplicate) {
      throw new DuplicateMessageException();
    }
  }

  /** O provedor devolveu um identificador que outra notificação já tem. Sem mensagem nem causa. */
  static final class DuplicateMessageException extends RuntimeException {

    DuplicateMessageException() {
      super(null, null, false, true);
    }
  }
}
