package io.github.okeimind.ops.cli;

import io.github.okeimind.audit.AuditEventTypes;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.iam.OrganizationCredentials;
import io.github.okeimind.iam.OrganizationCredentials.Issued;
import io.github.okeimind.iam.operator.OperatorIdentity;
import io.github.okeimind.tenancy.Organizations;
import io.github.okeimind.tenancy.Organizations.Status;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * O trabalho de cada comando da organização, dentro da transação que o {@code TenantContext} abriu
 * no escopo {@code org} da organização ({@code MANDATORY}: sem ela, o proxy recusa antes de
 * qualquer SQL). Cada método confere o operador primeiro, pela {@link OperatorIdentity}, e grava
 * com ele como ator.
 */
public class OrganizationOperations {

  private final TenantContext tenants;
  private final AuditTrail audit;
  private final Organizations organizations;
  private final OrganizationCredentials credentials;
  private final OperatorIdentity identity;

  public OrganizationOperations(
      TenantContext tenants,
      AuditTrail audit,
      Organizations organizations,
      OrganizationCredentials credentials,
      OperatorIdentity identity) {
    this.tenants = Objects.requireNonNull(tenants, "tenants");
    this.audit = Objects.requireNonNull(audit, "audit");
    this.organizations = Objects.requireNonNull(organizations, "organizations");
    this.credentials = Objects.requireNonNull(credentials, "credentials");
    this.identity = Objects.requireNonNull(identity, "identity");
  }

  /** Recusa pelo estado da organização, com o código curto da saída. */
  static final class OrganizationRefusedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String code;

    OrganizationRefusedException(String code) {
      super(code, null, false, false);
      this.code = code;
    }

    String code() {
      return code;
    }
  }

  /**
   * Cria a organização ativa, as cabeças da cadeia da organização nos dois ambientes, a primeira
   * credencial de organização no ambiente do escopo aberto e os eventos {@code
   * organization.created} e {@code credential.created} na cadeia desse ambiente.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Issued create(
      UUID organization,
      String name,
      UUID credential,
      Instant now,
      @Nullable String operatorArgument) {
    return identity.call(
        operatorArgument,
        () -> {
          TenantScope scope = tenants.currentScope();
          AuditScope chain = AuditScope.organization(organization);
          organizations.create(organization, name, now);
          audit.startChain(chain);
          tenants.switchScope(
              TenantScope.org(otherEnvironment(scope.environment()), organization),
              () -> {
                audit.startChain(chain);
                return null;
              });
          audit.append(chain, AuditEventTypes.ORGANIZATION_CREATED, Map.of());
          Issued issued = credentials.issue(credential, organization, scope.environment(), now);
          audit.append(
              chain,
              AuditEventTypes.CREDENTIAL_CREATED,
              Map.of("credential_id", issued.id().toString(), "scopes", issued.scopes()));
          return issued;
        });
  }

  /**
   * Emite mais uma credencial de organização no ambiente do escopo aberto, para organização ativa,
   * com {@code credential.created} na cadeia da organização nesse ambiente.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Issued issue(
      UUID organization, UUID credential, Instant now, @Nullable String operatorArgument) {
    return identity.call(
        operatorArgument,
        () -> {
          TenantScope scope = tenants.currentScope();
          Status current =
              organizations
                  .status(organization)
                  .orElseThrow(() -> new OrganizationRefusedException("organization_not_found"));
          if (current != Status.ACTIVE) {
            throw new OrganizationRefusedException("organization_not_active");
          }
          Issued issued = credentials.issue(credential, organization, scope.environment(), now);
          audit.append(
              AuditScope.organization(organization),
              AuditEventTypes.CREDENTIAL_CREATED,
              Map.of("credential_id", issued.id().toString(), "scopes", issued.scopes()));
          return issued;
        });
  }

  /**
   * Muda o estado da organização com {@code UPDATE (status)} no escopo aberto e grava o evento na
   * cadeia da organização do ambiente aberto e, pela troca de escopo, na do outro ambiente.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void changeStatus(
      UUID organization, Status from, Status to, @Nullable String operatorArgument) {
    String type =
        to == Status.DEACTIVATED
            ? AuditEventTypes.ORGANIZATION_DEACTIVATED
            : AuditEventTypes.ORGANIZATION_REACTIVATED;
    identity.run(
        operatorArgument,
        () -> {
          TenantScope scope = tenants.currentScope();
          AuditScope chain = AuditScope.organization(organization);
          Status current =
              organizations
                  .status(organization)
                  .orElseThrow(() -> new OrganizationRefusedException("organization_not_found"));
          if (current != from) {
            throw new OrganizationRefusedException(
                to == Status.DEACTIVATED
                    ? "organization_not_active"
                    : "organization_not_deactivated");
          }
          if (organizations.changeStatus(organization, to) != 1) {
            throw new OrganizationRefusedException("organization_not_found");
          }
          audit.append(chain, type, Map.of());
          tenants.switchScope(
              TenantScope.org(otherEnvironment(scope.environment()), organization),
              () -> audit.append(chain, type, Map.of()));
        });
  }

  static String otherEnvironment(String environment) {
    return environment.equals("production") ? "sandbox" : "production";
  }
}
