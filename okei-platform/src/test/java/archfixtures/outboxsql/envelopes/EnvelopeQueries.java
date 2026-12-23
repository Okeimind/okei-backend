package archfixtures.outboxsql.envelopes;

/** SQL de outra tabela. */
public class EnvelopeQueries {

  public String sql() {
    return "SELECT id FROM public.envelope";
  }
}
