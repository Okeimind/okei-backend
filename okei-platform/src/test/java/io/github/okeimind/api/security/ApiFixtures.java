package io.github.okeimind.api.security;

import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.db.CredentialFixtures.Spec;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Organizações, contas, credenciais e linhas da isca dos testes da API, gerados a cada execução.
 *
 * <ul>
 *   <li>Organização X: contas irmãs X1 e X2 em produção, X3 no sandbox e XOFF desativada;
 *       credencial da organização nos dois ambientes; em X1, uma credencial só de leitura, uma
 *       revogada, uma expirada e uma com {@code accounts:manage} gravada à força pelo
 *       administrador.
 *   <li>Organização Y: conta Y1 e credencial da organização.
 *   <li>Organização Z, desativável no meio do teste: Z1 em produção, Z2 no sandbox, credenciais da
 *       organização nos dois ambientes, uma revogada e uma expirada.
 * </ul>
 */
final class ApiFixtures {

  static final String PRODUCTION = "production";
  static final String SANDBOX = "sandbox";

  /** Instante inicial do relógio das aplicações de teste. */
  static final Instant START = Instant.parse("2026-03-02T12:00:00Z");

  private static final Instant CREATED = START.minusSeconds(86_400);

  static final List<String> ACCOUNT_SCOPES = List.of("envelopes:read", "envelopes:write");
  static final List<String> ORGANIZATION_SCOPES =
      List.of("accounts:manage", "envelopes:read", "envelopes:write");

  final UUID orgX = UUID.randomUUID();
  final UUID orgY = UUID.randomUUID();
  final UUID orgZ = UUID.randomUUID();
  final UUID x1 = UUID.randomUUID();
  final UUID x2 = UUID.randomUUID();
  final UUID x3Sandbox = UUID.randomUUID();
  final UUID xOff = UUID.randomUUID();
  final UUID y1 = UUID.randomUUID();
  final UUID z1 = UUID.randomUUID();
  final UUID z2Sandbox = UUID.randomUUID();

  Credential x1Key;
  Credential x1ReadOnly;
  Credential x1Revoked;
  Credential x1Expired;
  Credential x1WithAccountsManage;
  Credential x2Key;
  Credential x3SandboxKey;
  Credential xOffKey;
  Credential xOrgKey;
  Credential xOrgSandboxKey;
  Credential y1Key;
  Credential yOrgKey;
  Credential z1Key;
  Credential z2SandboxKey;
  Credential zOrgKey;
  Credential zOrgSandboxKey;
  Credential z1Revoked;
  Credential z1Expired;

  private ApiFixtures() {}

  static ApiFixtures create(ApiTestDatabase db) throws SQLException {
    ApiFixtures f = new ApiFixtures();
    for (UUID org : List.of(f.orgX, f.orgY, f.orgZ)) {
      db.createOrganization(org, CREATED);
    }
    db.createAccount(f.x1, f.orgX, PRODUCTION, CREATED);
    db.createAccount(f.x2, f.orgX, PRODUCTION, CREATED);
    db.createAccount(f.x3Sandbox, f.orgX, SANDBOX, CREATED);
    db.createAccount(f.xOff, f.orgX, PRODUCTION, CREATED);
    db.setAccountStatus(f.xOff, "deactivated");
    db.createAccount(f.y1, f.orgY, PRODUCTION, CREATED);
    db.createAccount(f.z1, f.orgZ, PRODUCTION, CREATED);
    db.createAccount(f.z2Sandbox, f.orgZ, SANDBOX, CREATED);

    db.insertBait(f.orgX, f.x1, PRODUCTION, "x1-a");
    db.insertBait(f.orgX, f.x1, PRODUCTION, "x1-b");
    db.insertBait(f.orgX, f.x2, PRODUCTION, "x2");
    db.insertBait(f.orgX, f.x3Sandbox, SANDBOX, "x3-sandbox");
    db.insertBait(f.orgX, f.xOff, PRODUCTION, "x-off");
    db.insertBait(f.orgY, f.y1, PRODUCTION, "y1");
    db.insertBait(f.orgZ, f.z1, PRODUCTION, "z1");
    db.insertBait(f.orgZ, f.z2Sandbox, SANDBOX, "z2-sandbox");

    f.x1Key = db.createCredential(account(f.orgX, f.x1, PRODUCTION));
    f.x1ReadOnly =
        db.createCredential(
            account(f.orgX, f.x1, PRODUCTION).withScopes(List.of("envelopes:read")));
    f.x1Revoked = db.createCredential(account(f.orgX, f.x1, PRODUCTION).revokedAt(CREATED));
    f.x1Expired =
        db.createCredential(account(f.orgX, f.x1, PRODUCTION).expiringAt(START.minusSeconds(1)));
    f.x1WithAccountsManage =
        db.createForbiddenAccountCredential(
            account(f.orgX, f.x1, PRODUCTION).withScopes(ORGANIZATION_SCOPES));
    f.x2Key = db.createCredential(account(f.orgX, f.x2, PRODUCTION));
    f.x3SandboxKey = db.createCredential(account(f.orgX, f.x3Sandbox, SANDBOX));
    f.xOffKey = db.createCredential(account(f.orgX, f.xOff, PRODUCTION));
    f.xOrgKey = db.createCredential(organization(f.orgX, PRODUCTION));
    f.xOrgSandboxKey = db.createCredential(organization(f.orgX, SANDBOX));
    f.y1Key = db.createCredential(account(f.orgY, f.y1, PRODUCTION));
    f.yOrgKey = db.createCredential(organization(f.orgY, PRODUCTION));
    f.z1Key = db.createCredential(account(f.orgZ, f.z1, PRODUCTION));
    f.z2SandboxKey = db.createCredential(account(f.orgZ, f.z2Sandbox, SANDBOX));
    f.zOrgKey = db.createCredential(organization(f.orgZ, PRODUCTION));
    f.zOrgSandboxKey = db.createCredential(organization(f.orgZ, SANDBOX));
    f.z1Revoked = db.createCredential(account(f.orgZ, f.z1, PRODUCTION).revokedAt(CREATED));
    f.z1Expired =
        db.createCredential(account(f.orgZ, f.z1, PRODUCTION).expiringAt(START.minusSeconds(1)));
    return f;
  }

  static Spec account(UUID organization, @Nullable UUID account, String environment) {
    return Spec.of(organization, account, environment, CREATED).withScopes(ACCOUNT_SCOPES);
  }

  static Spec organization(UUID organization, String environment) {
    return Spec.of(organization, null, environment, CREATED).withScopes(ORGANIZATION_SCOPES);
  }

  static String bearer(Credential credential) {
    return "Bearer " + credential.key();
  }
}
