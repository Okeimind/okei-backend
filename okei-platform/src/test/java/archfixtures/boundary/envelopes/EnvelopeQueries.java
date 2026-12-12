package archfixtures.boundary.envelopes;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Isca: DAO na raiz do pacote de {@code envelopes}, fora de {@code internal}. */
public class EnvelopeQueries {

  private final JdbcClient jdbc;

  public EnvelopeQueries(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }
}
