package io.github.okeimind.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave da trilha que precisam continuar nos guias: {@code docs/dev/audit.md}, a parte da
 * trilha e das estatísticas em {@code docs/dev/tenant-isolation.md} e o README. Confere os termos
 * na seção certa, sem fixar a frase.
 */
class AuditDocsTest {

  private static String audit;
  private static String tenantIsolation;
  private static String readme;

  @BeforeAll
  static void readGuides() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    audit = Files.readString(root.resolve("docs/dev/audit.md"), StandardCharsets.UTF_8);
    tenantIsolation =
        Files.readString(root.resolve("docs/dev/tenant-isolation.md"), StandardCharsets.UTF_8);
    readme = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8);
  }

  /** Texto da seção {@code ## heading} até a próxima seção de mesmo nível. */
  private static String section(String document, String heading) {
    int start = document.indexOf("\n## " + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    int end = document.indexOf("\n## ", start + 4);
    return end < 0 ? document.substring(start) : document.substring(start, end);
  }

  @Test
  void tablesCarryTheEnvironmentInTheChainKeyAndInTheCheckpoint() {
    assertThat(section(audit, "Tabelas"))
        .contains("audit_chain", "audit_event", "audit_checkpoint", "audit_checkpoint_leaf")
        .contains("(environment, scope_type, scope_id)")
        .contains("(environment, scope_type, scope_id, seq)")
        .contains("(environment, id)")
        .contains("(environment, checkpoint_id)")
        .contains("sem nenhum grant");
  }

  @Test
  void organizationScopeIsOneChainPerOrganizationAndEnvironmentWithoutAccount() {
    assertThat(section(audit, "Escopos e cadeias"))
        .contains("`envelope`", "`account`", "`organization`")
        .contains("uma cadeia por organização e ambiente")
        .contains("`account_id` é nulo se e só se");
  }

  @Test
  void hashCoversTheTenantAndTheEnvironment() {
    assertThat(section(audit, "Evento e hash"))
        .contains("SHA-256(JCS(evento sem o campo hash))")
        .contains("organization_id", "account_id", "environment", "on_behalf_of")
        .contains("tenant fica no nível de cima")
        .contains("não prova");
  }

  @Test
  void headTriggersAndColumnGrantsAreDescribed() {
    assertThat(section(audit, "Cabeça da cadeia"))
        .contains("audit_chain_guard", "audit_event_chains", "audit_event_immutable")
        .contains("audit_event_head_covers")
        .contains("sem função `SECURITY DEFINER`")
        .contains("`app_api`, `app_worker` e `app_seal`")
        .contains("`UPDATE` só em `last_seq` e `last_hash`");
  }

  @Test
  void appendDescribesTheTransactionTheLockTheClockAndTheReturn() {
    assertThat(section(audit, "Append"))
        .contains("MANDATORY")
        .contains("AuditOutsideTransactionException")
        .contains("FOR UPDATE")
        .contains("`Clock` depois da trava")
        .contains("AppendedEvent")
        .contains("startChain");
  }

  @Test
  void actorComesFromTheActorContextAndOnBehalfOfIsCalculated() {
    assertThat(section(audit, "Ator"))
        .contains("ActorContext")
        .contains("ScopedValue")
        .contains("`platform` só é aceito nos tipos automáticos")
        .contains("`on_behalf_of` é calculado pelo `append`, nunca informado")
        .contains("`JobRunner` não declara ator");
  }

  @Test
  void ruleFourAndTheLimitsAreDeclared() {
    assertThat(section(audit, "Regra 4 do ArchitectureTest"))
        .contains("SUPPORTS")
        .contains("autochamada");
    assertThat(section(audit, "Limites"))
        .contains("app_migrator")
        .contains("desliga os gatilhos")
        .contains("hash errado")
        .contains("verificador");
  }

  @Test
  void tenantGuideHasTheTrailTablesAndTheStatisticsRule() {
    assertThat(section(tenantIsolation, "Trilha encadeada"))
        .contains("audit_chain", "audit_event", "audit_checkpoint", "audit_checkpoint_leaf");
    assertThat(section(tenantIsolation, "Estatísticas do planejador"))
        .contains("SET STATISTICS 0")
        .contains("pg_clear_attribute_stats")
        .contains("StatisticsCatalogIT")
        .contains("audit_event.payload", "api_credential.secret_sha256", "job.lease_token")
        .contains("row_security_active");
  }

  @Test
  void readmeCitesTheTrailMigrationAndTheStatisticsTest() {
    assertThat(readme)
        .contains("V11__audit_trail.sql")
        .contains("docs/dev/audit.md")
        .contains("StatisticsCatalogIT");
  }
}
