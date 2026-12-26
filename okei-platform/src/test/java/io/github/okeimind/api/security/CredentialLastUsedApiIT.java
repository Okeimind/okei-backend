package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.ops.CapturedLogs;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.Environment;

/** O último uso pela API real: da requisição autenticada à linha, sem banco na requisição. */
class CredentialLastUsedApiIT extends ApiTestBase {

  private static final String PATH = "/v1/test/baits";

  @Autowired
  @Qualifier("lastUsedFlusher")
  private SmartLifecycle flusher;

  @Autowired private Environment environment;

  /** Parar grava o que está pendente, e a aplicação do teste segue com o agendador de volta. */
  private void flush() {
    flusher.stop();
    flusher.start();
  }

  private long updates() {
    return recording().statements().stream().filter(sql -> sql.contains("last_used_at")).count();
  }

  @Test
  void aHundredRequestsMakeOneWriteWithTheInstantOfTheLast() throws Exception {
    Credential credential = db.createCredential(ApiFixtures.account(f.orgX, f.x1, "production"));
    flush();
    recording().clear();

    for (int i = 0; i < 100; i++) {
      clock.advance(Duration.ofMillis(10));
      assertThat(http.get(PATH, bearer(credential)).statusCode()).isEqualTo(200);
    }
    Instant last = clock.instant();

    assertThat(updates()).as("a requisição não grava").isZero();
    assertThat(lastUsed(credential)).isNull();

    flush();

    assertThat(updates()).isEqualTo(1);
    assertThat(lastUsed(credential)).isEqualTo(last);
  }

  @Test
  void aRequestWithAWrongSecretIsNotAUse() throws Exception {
    Credential credential = db.createCredential(ApiFixtures.account(f.orgX, f.x1, "production"));
    Credential other = db.createCredential(ApiFixtures.account(f.orgX, f.x1, "production"));

    assertThat(
            http.get(PATH, "Bearer ak_live_" + credential.keyId() + "." + other.secret())
                .statusCode())
        .isEqualTo(401);
    flush();

    assertThat(lastUsed(credential)).isNull();
  }

  /** A transação de negócio que segura a linha não segura a requisição da mesma credencial. */
  @Test
  void aLockedRowDoesNotHoldTheRequestAndIsWrittenLater() throws Exception {
    Credential credential = db.createCredential(ApiFixtures.account(f.orgX, f.x1, "production"));
    try (Connection business = db.admin();
        Statement statement = business.createStatement()) {
      business.setAutoCommit(false);
      statement.execute(
          "SELECT id FROM public.api_credential WHERE id = '" + credential.id() + "' FOR UPDATE");

      assertThat(http.get(PATH, bearer(credential)).statusCode()).isEqualTo(200);
      flush();

      assertThat(lastUsed(credential)).isNull();
      business.rollback();
    }

    flush();

    assertThat(lastUsed(credential)).isEqualTo(clock.instant());
  }

  /**
   * As duas gravações que falham e vão para o log: a linha presa por outra transação e a linha que
   * sumiu depois da requisição. O log diz o que houve, sem nada que aponte a credencial.
   */
  @Test
  void theFailedWritesLeaveNothingOfTheCredentialInTheLog() throws Exception {
    Credential locked = db.createCredential(ApiFixtures.account(f.orgX, f.x1, "production"));
    Credential gone = db.createCredential(ApiFixtures.account(f.orgX, f.x1, "production"));
    flush();
    List<String> lines;
    try (CapturedLogs captured = CapturedLogs.start();
        Connection business = db.admin();
        Statement statement = business.createStatement()) {
      assertThat(http.get(PATH, bearer(locked)).statusCode()).isEqualTo(200);
      assertThat(http.get(PATH, bearer(gone)).statusCode()).isEqualTo(200);
      statement.execute("DELETE FROM public.api_credential WHERE id = '" + gone.id() + "'");
      business.setAutoCommit(false);
      statement.execute(
          "SELECT id FROM public.api_credential WHERE id = '" + locked.id() + "' FOR UPDATE");

      flush();

      business.rollback();
      lines = captured.lines();
    }

    assertThat(lines).anyMatch(line -> line.contains("last use of a credential postponed"));
    assertThat(lines).anyMatch(line -> line.contains("last use of a credential matched no row"));
    for (Credential credential : List.of(locked, gone)) {
      assertThat(credential.traces())
          .allSatisfy(trace -> assertThat(lines).noneMatch(line -> line.contains(trace)));
      assertThat(lines).noneMatch(line -> line.contains(credential.id().toString()));
    }
  }

  /** No desligamento, o pool ainda está aberto quando a última gravação corre. */
  @Test
  void anOrderlyShutdownWritesTheLastUse() throws Exception {
    Credential credential = db.createCredential(ApiFixtures.account(f.orgX, f.x1, "production"));
    Instant used;
    try (ApiInstance instance =
        ApiInstance.start(environment.getRequiredProperty(HmacKeys.BUCKET_KEY))) {
      assertThat(instance.http.get(PATH, bearer(credential)).statusCode()).isEqualTo(200);
      used = instance.clock.instant();
      assertThat(lastUsed(credential)).isNull();
    }

    assertThat(lastUsed(credential)).isEqualTo(used);
  }

  private @Nullable Instant lastUsed(Credential credential) throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT last_used_at FROM public.api_credential WHERE id = ?")) {
      statement.setObject(1, credential.id());
      try (ResultSet row = statement.executeQuery()) {
        assertThat(row.next()).isTrue();
        OffsetDateTime value = row.getObject(1, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
      }
    }
  }
}
