package archfixtures.outboxsql.envelopes;

/** Isca: o texto do SQL guardado numa constante, usada por outra classe. */
public final class OutboxSqlHolder {

  public static final String SQL = "insert into outbox_event (event_id) values (?)";

  private OutboxSqlHolder() {}
}
