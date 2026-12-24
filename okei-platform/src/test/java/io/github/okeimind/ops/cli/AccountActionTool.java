package io.github.okeimind.ops.cli;

import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditEventTypes;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.iam.operator.OperatorIdentity;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Ferramenta interna só de teste que age numa conta, como as ferramentas internas futuras: abre o
 * escopo da conta, passa pela {@link OperatorIdentity} e grava um evento na cadeia da conta. O ator
 * e o {@code on_behalf_of} vêm do contexto declarado, nunca de argumento.
 */
final class AccountActionTool {

  private final TenantContext tenants;
  private final OperatorIdentity identity;
  private final AuditTrail audit;

  AccountActionTool(TenantContext tenants, OperatorIdentity identity, AuditTrail audit) {
    this.tenants = tenants;
    this.identity = identity;
    this.audit = audit;
  }

  AppendedEvent act(
      String environment, UUID organization, UUID account, @Nullable String operatorArgument) {
    return tenants.call(
        TenantScope.account(environment, organization, account),
        status ->
            identity.call(
                operatorArgument,
                () ->
                    audit.append(
                        AuditScope.account(account),
                        AuditEventTypes.ACCOUNT_UPDATED,
                        Map.of("changed_fields", List.of("name")))));
  }
}
