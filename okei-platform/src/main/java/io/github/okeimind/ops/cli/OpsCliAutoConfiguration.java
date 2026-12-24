package io.github.okeimind.ops.cli;

import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.iam.OrganizationCredentials;
import io.github.okeimind.iam.operator.OperatorIdentity;
import io.github.okeimind.iam.operator.Operators;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.Organizations;
import io.github.okeimind.tenancy.TenantContext;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

/** Os comandos da ferramenta e a conferência do papel do banco, só no perfil {@code ops}. */
@AutoConfiguration(
    afterName = {
      "io.github.okeimind.tenancy.internal.TenancyAutoConfiguration",
      "io.github.okeimind.audit.internal.AuditAutoConfiguration",
      "io.github.okeimind.iam.internal.OperatorAutoConfiguration",
      "org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration"
    })
@Profile("ops")
public class OpsCliAutoConfiguration {

  @Bean
  OpsDatabaseRole opsDatabaseRole(DataSource dataSource) {
    return new OpsDatabaseRole(dataSource);
  }

  @Bean
  OrganizationOperations organizationOperations(
      TenantContext tenants,
      AuditTrail audit,
      Organizations organizations,
      OrganizationCredentials credentials,
      OperatorIdentity identity) {
    return new OrganizationOperations(tenants, audit, organizations, credentials, identity);
  }

  @Bean
  OpsCommands opsCommands(
      TenantContext tenants,
      OrganizationOperations operations,
      Operators operators,
      UuidV7Generator ids,
      Clock clock) {
    return new OpsCommands(tenants, operations, operators, ids, clock);
  }
}
