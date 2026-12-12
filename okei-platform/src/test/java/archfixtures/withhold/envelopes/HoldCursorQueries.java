package archfixtures.withhold.envelopes;

/** Isca: SQL com cursor que sobrevive ao commit, quebrado em duas linhas. */
public class HoldCursorQueries {

  static final String DECLARE =
      """
      DECLARE envelopes CURSOR WITH
        HOLD FOR SELECT id FROM envelope
      """;
}
