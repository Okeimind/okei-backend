package archfixtures.tenant.iam.internal;

import io.github.okeimind.tenancy.TenantScoped;
import org.springframework.jdbc.core.simple.JdbcClient;

public class CredentialDao implements TenantScoped {

  private final JdbcClient jdbc;

  public CredentialDao(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }
}
