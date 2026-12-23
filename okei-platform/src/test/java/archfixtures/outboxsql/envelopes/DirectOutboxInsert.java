package archfixtures.outboxsql.envelopes;

/** Isca: SQL de gravação do outbox fora do repositório. */
public class DirectOutboxInsert {

  public String sql() {
    return "INSERT INTO public.outbox_event (event_id) VALUES (?)";
  }
}
