package archfixtures.statepurity.envelopes.state;

import javax.sql.DataSource;

public class JdbcMachine {

  private final DataSource dataSource;

  public JdbcMachine(DataSource dataSource) {
    this.dataSource = dataSource;
  }

  public DataSource dataSource() {
    return dataSource;
  }
}
