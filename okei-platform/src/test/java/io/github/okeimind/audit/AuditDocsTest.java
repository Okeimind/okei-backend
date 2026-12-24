package io.github.okeimind.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
  void catalogListsTheTypesTheShapesTheMarksAndTheNormalization() {
    String catalog = section(audit, "Catálogo de eventos");
    assertThat(catalog)
        .contains("AuditCatalog", "AuditEventTypes", "AuditHmac", "PersonalField")
        .contains("tipo automático", "tipo de webhook")
        .contains("`envelope.*`, `signer.*` e `document.*`")
        .contains("Nenhum tipo de conta, credencial ou organização é marcado")
        .contains("UNKNOWN_TYPE", "UNKNOWN_FIELD", "MISSING_FIELD", "INVALID_FIELD")
        .contains("Normalização antes do HMAC")
        .contains("E.164", "NFC", "ISO-8601")
        .contains("64 hexadecimais minúsculos")
        .contains("tipo exato `otp.sent`")
        .contains("inclusive `otp.attempted`, `otp.blocked` e qualquer outro `otp.*`")
        .contains("ENUM_LIST")
        .contains("um por canal mudado")
        .contains("O catálogo não se troca");
    for (String type : AuditPayloadTest.ALL_TYPES) {
      assertThat(catalog).as(type).contains("`" + type + "`");
    }
    assertThat(section(audit, "Append"))
        .contains("caractere nulo")
        .contains("22P05")
        .contains("surrogate isolado")
        .contains("2^53 - 1")
        .contains("antes da canonicalização");
  }

  @Test
  void proofScenariosAndTheirLimitsAreDeclaredWithTheTestThatShowsEach() {
    assertThat(section(audit, "Prova de ponta a ponta"))
        .contains("carimbo novo", "cauda ancorada de novo", "Segunda versão", "outro ambiente")
        .contains("Campo pessoal em claro", "Força bruta sem a chave", "não é computável")
        .contains("docs/runbooks/restauracao-pos-expurgo.md")
        .contains("só como o escopo da folha");
    String limits = section(audit, "Limites da prova");
    assertThat(limits)
        .contains("Evento inventado", "Âncora parada", "WORM local", "Conferência diária")
        .contains("nem depois de reiniciar o `worker`", "abaixo da marca")
        .contains("- Operador declarado: ", "`app_ops`", "sem consultar a tabela `operator`")
        .contains("- Provedor da WORM: ", "não há testemunha independente dele")
        .contains("- Âncora parada por configuração: fora do modo local, o `worker` não sobe")
        .contains("366 dias", "`okei.jobs.poll-interval` e `okei.jobs.lease`")
        .contains("o alerta `security_control_stale` ainda não está configurado")
        .doesNotContain("não limita os intervalos")
        .contains("por até 8 dias")
        .contains("A união das lápides não protege de quem lê essas cópias");
    for (String shown :
        List.of(
            "audit.AuditProofLimitsIT.anInventedEventAfterTheLastCheckpointIsAnchoredByTheNext",
            "audit.AuditProofLimitsIT.aStoppedWorkerLeavesAGapAndAnAlertAndIsNotPrevented",
            "privacy.KeystoreWalCycleIT"
                + ".withoutTheCycleARecycledSegmentKeepsTheKeyAndTheCycleRemovesIt",
            "privacy.DestructionRestoreIT"
                + ".combinedRestoreBringsTheKeyBackAndOnlyTheWormTombstoneRemovesItAgain")) {
      assertThat(limits).contains("`" + shown.substring(shown.indexOf('.') + 1) + "`");
      int method = shown.lastIndexOf('.');
      assertThat(
              ProofCoverageTest.problem(
                  shown.substring(0, method) + "#" + shown.substring(method + 1)))
          .as(shown)
          .isNull();
    }
    assertThat(limits)
        .contains("`AuditProofIT.middleCheckpointReplacedAndTheNextRestampedDifferFromTheWorm`");
    assertThat(readme).contains("docs/runbooks/restauracao-pos-expurgo.md", "RunbookRestoreIT");
  }

  @Test
  void keyDestructionEventAndItemThreeAreDescribed() {
    assertThat(section(audit, "Evento de destruição de chave"))
        .contains("signer.key_destroyed")
        .contains("KeyDestructionHook")
        .contains("mesma transação")
        .contains("TenantContext")
        .contains("`signer_id`, `key_ref`, motivo")
        .contains("ActorContext")
        .contains("relatório da união lista o `key_ref`");
    assertThat(section(audit, "Item 3 do verificador de destruição"))
        .contains("list_destroyed_key_events(p_after uuid, p_limit integer)")
        .contains("key_destruction_incomplete")
        .contains("lápide sem evento, evento sem lápide e mais de um evento")
        .contains("`app_worker`")
        .contains("BYPASSRLS")
        .contains("sem sinal")
        .contains("audit_event_destroyed_key_ref_idx")
        .contains("toInvestigate")
        .contains("correctable=false");
    assertThat(section(audit, "Evento de destruição de chave"))
        .contains("a lápide da WORM, gravada no passo 1, fica");
    assertThat(section(audit, "Limites"))
        .contains("Campo `HMAC` aceita quaisquer 64 hexadecimais minúsculos")
        .contains("não prova a origem");
    assertThat(section(audit, "Append")).contains("cópia imutável");
    assertThat(section(tenantIsolation, "Funções de bootstrap"))
        .contains("list_destroyed_key_events(uuid, integer)")
        .contains("V16__list_destroyed_key_events.sql");
  }

  @Test
  void readmeCitesTheTrailMigrationAndTheStatisticsTest() {
    assertThat(readme)
        .contains("V11__audit_trail.sql")
        .contains("V16__list_destroyed_key_events.sql")
        .contains("docs/dev/audit.md")
        .contains("StatisticsCatalogIT");
  }
}
