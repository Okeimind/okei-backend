package archfixtures.outboxsql.webhooks.internal.outbox;

/** O repositório, único lugar com o SQL do outbox. */
public class OutboxRepository {

  public String sql() {
    return "INSERT INTO public.outbox_event (event_id) VALUES (?)";
  }
}
