package archfixtures.withhold.envelopes;

/** Cumpre a regra: cursor comum e palavras parecidas fora de SQL. */
public class PlainQueries {

  static final String DECLARE = "DECLARE envelopes CURSOR WITHOUT HOLD FOR SELECT id FROM envelope";

  static final String NOTE = "with holdability of the driver default";
}
