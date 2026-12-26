package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.PRODUCTION;
import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.db.CredentialFixtures.Spec;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.idempotency.Idempotent;
import io.github.okeimind.idempotency.IdempotentResource;
import io.github.okeimind.idempotency.ReplayReader;
import io.github.okeimind.idempotency.TestHolds;
import io.github.okeimind.idempotency.TestHolds.Hold;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.coyote.AbstractProtocol;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.tomcat.ConfigurableTomcatWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * A nova leitura contra o PostgreSQL, conectada como {@code app_api}: a mudança que o cache ainda
 * não viu recusa a gravação e não a leitura, também com {@code Idempotency-Key} e com a credencial
 * de organização agindo numa conta. As rotas são de teste, com os escopos de produção.
 */
@Import({
  WriteRevalidationTestController.class,
  CredentialWriteRevalidationIT.BaitController.class,
  CredentialWriteRevalidationIT.Wiring.class
})
class CredentialWriteRevalidationIT extends ApiTestBase {

  private static final String CREDENTIALS = WriteRevalidationTestController.PATH + "/credentials";
  private static final String ENVELOPES = WriteRevalidationTestController.PATH + "/envelopes";
  private static final String BAITS = WriteRevalidationTestController.PATH + "/baits";
  private static final String BAIT_RESOURCE = "test_revalidation_bait";
  private static final long LIMIT_SECONDS = 60;
  private static final List<String> SCOPES =
      List.of("credentials:manage", "envelopes:write", "webhooks:manage");

  private UUID organization;
  private UUID account;
  private UUID sibling;
  private Credential ofAccount;
  private Credential ofOrganization;

  @Autowired private TestHolds holds;

  @BeforeEach
  void createCredentialsAndLoadThemIntoTheCache() throws Exception {
    Instant created = clock.instant().minusSeconds(60);
    organization = UUID.randomUUID();
    account = UUID.randomUUID();
    db.createOrganization(organization, created);
    db.createAccount(account, organization, PRODUCTION, created);
    sibling = UUID.randomUUID();
    db.createAccount(sibling, organization, PRODUCTION, created);
    ofAccount =
        db.createCredential(Spec.of(organization, account, PRODUCTION, created).withScopes(SCOPES));
    ofOrganization =
        db.createCredential(Spec.of(organization, null, PRODUCTION, created).withScopes(SCOPES));
    for (Credential credential : List.of(ofAccount, ofOrganization)) {
      assertThat(write(credential).statusCode()).as("controle").isEqualTo(200);
    }
    WriteRevalidationTestController.CALLS.set(0);
    BaitController.CALLS.set(0);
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

  // Idempotency-Key e conta-alvo, com uma linha gravada de verdade

  /** Quem pede: a credencial da conta, ou a da organização agindo na mesma conta. */
  enum Author {
    ACCOUNT,
    ORGANIZATION_FOR_THE_ACCOUNT
  }

  private Credential credentialOf(Author author) {
    return author == Author.ACCOUNT ? ofAccount : ofOrganization;
  }

  private HttpResponse<String> createBait(Author author, @Nullable String requestKey) {
    return author == Author.ACCOUNT
        ? createBait(ofAccount, null, requestKey, null)
        : createBait(ofOrganization, account, requestKey, null);
  }

  private HttpResponse<String> createBait(
      Credential credential,
      @Nullable UUID target,
      @Nullable String requestKey,
      @Nullable String hold) {
    Map<String, String> headers = new TreeMap<>(ApiHttp.auth(bearer(credential)));
    if (requestKey != null) {
      headers.put("Idempotency-Key", requestKey);
    }
    if (hold != null) {
      headers.put(TestHolds.HEADER, hold);
    }
    return http.send(
        "POST", target == null ? BAITS : BAITS + "?account_id=" + target, headers, null);
  }

  private static String newRequestKey() {
    return UUID.randomUUID().toString();
  }

  private static String idOf(HttpResponse<String> created) {
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    return ApiHttp.json(created).get("id").asString();
  }

  /** Registros de idempotência da organização, lidos como administrador. */
  private int records() throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT count(*) FROM public.idempotency_record WHERE organization_id = ?")) {
      statement.setObject(1, organization);
      try (ResultSet row = statement.executeQuery()) {
        row.next();
        return row.getInt(1);
      }
    }
  }

  @ParameterizedTest
  @EnumSource(Author.class)
  void aCurrentCredentialRepeatsTheRequestAndGetsTheSameResource(Author author) throws Exception {
    String requestKey = newRequestKey();
    String id = idOf(createBait(author, requestKey));

    assertThat(idOf(createBait(author, requestKey))).isEqualTo(id);

    assertThat(BaitController.CALLS).hasValue(1);
    assertThat(db.baitLabels(account)).containsExactly(id);
    assertThat(db.baitLabels(sibling)).isEmpty();
    assertThat(records()).isEqualTo(1);
    assertThat(recording().statements())
        .as("a nova leitura vale também para a repetição")
        .filteredOn(sql -> sql.contains("resolve_credential"))
        .hasSize(2);
  }

  /** O recurso já existe e a credencial ainda está no cache: a repetição não o devolve. */
  @ParameterizedTest
  @EnumSource(Author.class)
  void aRevokedCredentialGetsNeitherTheRepetitionNorANewResource(Author author) throws Exception {
    String requestKey = newRequestKey();
    String id = idOf(createBait(author, requestKey));
    db.revoke(credentialOf(author).id(), clock.instant());

    HttpResponse<String> repeated = createBait(author, requestKey);
    HttpResponse<String> another = createBait(author, newRequestKey());
    HttpResponse<String> withoutKey = createBait(author, null);

    for (HttpResponse<String> refused : List.of(repeated, another, withoutKey)) {
      assertThat(refused.statusCode()).isEqualTo(401);
      assertThat(refused.body()).doesNotContain(id);
    }
    assertThat(BaitController.CALLS).hasValue(1);
    assertThat(db.baitLabels(account)).containsExactly(id);
    assertThat(records()).isEqualTo(1);
  }

  @Test
  void aDeactivatedOrganizationStopsItsCredentialActingForAnAccount() throws Exception {
    db.setOrganizationStatus(organization, "deactivated");

    HttpResponse<String> refused = createBait(Author.ORGANIZATION_FOR_THE_ACCOUNT, newRequestKey());

    assertThat(refused.statusCode()).isEqualTo(403);
    assertThat(BaitController.CALLS).hasValue(0);
    assertThat(db.baitLabels(account)).isEmpty();
    assertThat(records()).isZero();
  }

  /** O segundo pedido chega com o primeiro parado dentro da transação, e não espera por ele. */
  @ParameterizedTest
  @EnumSource(Author.class)
  void aSecondRequestDuringTheFirstIsAConflictAndNotAnError(Author author) throws Exception {
    String requestKey = newRequestKey();
    String name = UUID.randomUUID().toString();
    UUID target = author == Author.ACCOUNT ? null : account;
    Hold hold = holds.arm(name);
    CompletableFuture<HttpResponse<String>> first =
        CompletableFuture.supplyAsync(
            () -> createBait(credentialOf(author), target, requestKey, name));
    HttpResponse<String> second;
    try {
      hold.awaitEntered();
      second = createBait(credentialOf(author), target, requestKey, null);
    } finally {
      hold.release();
    }
    String id = idOf(first.get(LIMIT_SECONDS, TimeUnit.SECONDS));

    assertThat(second.statusCode()).isEqualTo(409);
    assertThat(second.body()).contains("idempotency_key_in_use");
    assertThat(idOf(createBait(author, requestKey))).isEqualTo(id);
    assertThat(BaitController.CALLS).hasValue(1);
    assertThat(db.baitLabels(account)).containsExactly(id);
    assertThat(records()).isEqualTo(1);
  }

  /**
   * A organização é dona da chave, e o registro da outra conta não é visível neste escopo: quem
   * recusa é o índice único, depois de o método já ter gravado. O savepoint e a transação de fora
   * desfazem tudo.
   */
  @Test
  void theSameRequestKeyForAnotherAccountUndoesTheWrite() throws Exception {
    String requestKey = newRequestKey();
    String id = idOf(createBait(ofOrganization, account, requestKey, null));

    HttpResponse<String> refused = createBait(ofOrganization, sibling, requestKey, null);

    assertThat(refused.statusCode()).isEqualTo(422);
    assertThat(refused.body()).contains("idempotency_key_reused");
    assertThat(BaitController.CALLS).as("o método rodou nas duas contas").hasValue(2);
    assertThat(db.baitLabels(sibling)).isEmpty();
    assertThat(db.baitLabels(account)).containsExactly(id);
    assertThat(records()).isEqualTo(1);
  }

  /** A linha de controle prova que a captura estava ligada: o 401 não escreve nada. */
  @ParameterizedTest
  @EnumSource(Author.class)
  void theRefusalLeavesNothingOfTheCredentialInTheLog(Author author) throws Exception {
    Credential credential = credentialOf(author);
    db.revoke(credential.id(), clock.instant());
    String control = UUID.randomUUID().toString();
    List<String> lines;
    HttpResponse<String> refused;
    try (CapturedLogs captured = CapturedLogs.start()) {
      LoggerFactory.getLogger(CredentialWriteRevalidationIT.class).info("control {}", control);
      refused = createBait(author, newRequestKey());
      lines = captured.lines();
    }

    assertThat(refused.statusCode()).isEqualTo(401);
    assertThat(lines).anyMatch(line -> line.contains(control));
    assertThat(credential.traces())
        .allSatisfy(trace -> assertThat(lines).noneMatch(line -> line.contains(trace)))
        .allSatisfy(trace -> assertThat(refused.body()).doesNotContain(trace));
    assertThat(lines).noneMatch(line -> line.contains(credential.id().toString()));
  }

  record Bait(UUID id) implements IdempotentResource {}

  /** Rota só de teste que grava uma linha da isca na conta do escopo do ator. */
  @TestComponent
  @RestController
  static class BaitController {

    /** Vezes que o corpo do método rodou. */
    static final AtomicInteger CALLS = new AtomicInteger();

    private final TenantContext tenants;
    private final ApiBaitRepository baits;
    private final TestHolds holds;

    BaitController(TenantContext tenants, ApiBaitRepository baits, TestHolds holds) {
      this.tenants = tenants;
      this.baits = baits;
      this.holds = holds;
    }

    @PostMapping(BAITS)
    @RequiresTargetAccount
    @PreAuthorize("hasAuthority('SCOPE_credentials:manage')")
    @Idempotent(resource = BAIT_RESOURCE)
    ResponseEntity<?> create(
        @AuthenticationPrincipal RequestActor actor,
        @RequestHeader(name = TestHolds.HEADER, required = false) @Nullable String hold) {
      CALLS.incrementAndGet();
      TenantScope scope = actor.scope();
      UUID account = Objects.requireNonNull(scope.accountId());
      UUID id = UUID.randomUUID();
      tenants.run(
          scope,
          status ->
              baits.insert(scope.organizationId(), account, scope.environment(), id.toString()));
      if (hold != null) {
        holds.reached(hold);
      }
      return ResponseEntity.status(HttpStatus.CREATED).body(new Bait(id));
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class Wiring {

    @Bean
    TestHolds testHolds() {
      return new TestHolds();
    }

    /** Relê a linha pelo id, que é o rótulo dela, no escopo da requisição. */
    @Bean
    ReplayReader baitReader(ApiBaitRepository baits) {
      return new ReplayReader() {
        @Override
        public String resource() {
          return BAIT_RESOURCE;
        }

        @Override
        public Optional<?> read(UUID id) {
          return baits.withLabel(id.toString()).stream().findFirst().map(label -> new Bait(id));
        }
      };
    }

    /** O Tomcat dos testes da API tem uma thread, e dois pedidos ao mesmo tempo pedem mais. */
    @Bean
    WebServerFactoryCustomizer<ConfigurableTomcatWebServerFactory> moreThanOneThread() {
      return factory ->
          factory.addConnectorCustomizers(connector -> {
            if (connector.getProtocolHandler() instanceof AbstractProtocol<?> protocol) {
              protocol.setMaxThreads(4);
            }
          });
    }
  }
}
