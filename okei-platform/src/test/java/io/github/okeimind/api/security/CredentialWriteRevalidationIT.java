package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.PRODUCTION;
import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.db.CredentialFixtures.Spec;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Import;

/**
 * A nova leitura contra o PostgreSQL, conectada como {@code app_api}: a mudança que o cache ainda
 * não viu recusa a gravação e não a leitura. As rotas são de teste, com os escopos de produção.
 */
@Import(WriteRevalidationTestController.class)
class CredentialWriteRevalidationIT extends ApiTestBase {

  private static final String CREDENTIALS = WriteRevalidationTestController.PATH + "/credentials";
  private static final String ENVELOPES = WriteRevalidationTestController.PATH + "/envelopes";
  private static final List<String> SCOPES =
      List.of("credentials:manage", "envelopes:write", "webhooks:manage");

  private UUID organization;
  private UUID account;
  private Credential ofAccount;
  private Credential ofOrganization;

  @BeforeEach
  void createCredentialsAndLoadThemIntoTheCache() throws Exception {
    Instant created = clock.instant().minusSeconds(60);
    organization = UUID.randomUUID();
    account = UUID.randomUUID();
    db.createOrganization(organization, created);
    db.createAccount(account, organization, PRODUCTION, created);
    ofAccount =
        db.createCredential(Spec.of(organization, account, PRODUCTION, created).withScopes(SCOPES));
    ofOrganization =
        db.createCredential(Spec.of(organization, null, PRODUCTION, created).withScopes(SCOPES));
    for (Credential credential : List.of(ofAccount, ofOrganization)) {
      assertThat(write(credential).statusCode()).as("controle").isEqualTo(200);
    }
    WriteRevalidationTestController.CALLS.set(0);
    recording().clear();
  }

  private HttpResponse<String> write(Credential credential) {
    return http.send("POST", CREDENTIALS, ApiHttp.auth(bearer(credential)), null);
  }

  /** A mesma chave, no mesmo instante: a leitura e a gravação de negócio seguem pelo cache. */
  private void onlyTheAccessChangeIsRefused(Credential credential, int status) {
    HttpResponse<String> refused = write(credential);

    assertThat(refused.statusCode()).isEqualTo(status);
    assertThat(WriteRevalidationTestController.CALLS).hasValue(0);
    assertThat(http.get(CREDENTIALS, bearer(credential)).statusCode()).isEqualTo(200);
    assertThat(http.send("POST", ENVELOPES, ApiHttp.auth(bearer(credential)), null).statusCode())
        .isEqualTo(200);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aRevokedCredentialStillInTheCacheChangesNothing(boolean accountCredential) throws Exception {
    Credential credential = accountCredential ? ofAccount : ofOrganization;
    db.revoke(credential.id(), clock.instant());

    onlyTheAccessChangeIsRefused(credential, 401);

    assertThat(recording().statements())
        .filteredOn(sql -> sql.contains("resolve_credential"))
        .hasSize(1);
  }

  @Test
  void aDeactivatedAccountStillInTheCacheChangesNothing() throws Exception {
    db.setAccountStatus(account, "deactivated");

    onlyTheAccessChangeIsRefused(ofAccount, 403);
  }

  @Test
  void aDeactivatedOrganizationStillInTheCacheChangesNothing() throws Exception {
    db.setOrganizationStatus(organization, "deactivated");

    onlyTheAccessChangeIsRefused(ofOrganization, 403);
  }
}
