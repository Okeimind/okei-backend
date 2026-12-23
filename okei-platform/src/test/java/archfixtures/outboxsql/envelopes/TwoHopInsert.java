package archfixtures.outboxsql.envelopes;

/** Isca em dois saltos: usa a constante de outra classe. */
public class TwoHopInsert {

  public String sql() {
    return OutboxSqlHolder.SQL;
  }
}
