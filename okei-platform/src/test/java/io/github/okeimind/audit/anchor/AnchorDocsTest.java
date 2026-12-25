package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave do guia {@code docs/dev/anchor.md}, na seção certa, sem fixar a frase: o job por
 * ambiente, a periodicidade, a ordem WORM antes do banco, o anterior lido da WORM, a parada
 * persistente e o reconhecimento, os alertas e as métricas, o job fora da fila, a conferência
 * parcial depois de regravar, o que a simulação não prova e os riscos aceitos. As listas esperadas
 * ficam fixas aqui.
 */
class AnchorDocsTest {

  private static String guide;
  private static String keystore;
  private static String readme;
  private static String audit;

  /** Provedores de armazenamento S3 conhecidos, em ordem alfabética. */
  private static final Pattern NAMED_PROVIDER =
      Pattern.compile(
          "\\b(akamai|alibaba|amazon|aws|azure|backblaze|b2|cloudflare|r2|digitalocean|exoscale"
              + "|google|hetzner|ibm|idrive|impossible cloud|ionos|linode|magalu|oracle|ovh"
              + "|scaleway|storj|tigris|vultr|wasabi)\\b",
          Pattern.CASE_INSENSITIVE);

  private static final Pattern NAMED_REGION =
      Pattern.compile(
          "\\b(af|ap|ca|eu|il|me|mx|sa|us)-[a-z]{2,}-[0-9]+\\b", Pattern.CASE_INSENSITIVE);

  /** Ferramentas citadas nos textos cujo nome traz o de um provedor. */
  private static final Pattern TOOLS =
      Pattern.compile("SDK da AWS|AWS SDK v2|Amazon Q\\b|google-java-format");

  @BeforeAll
  static void readGuides() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    guide = Files.readString(root.resolve("docs/dev/anchor.md"), StandardCharsets.UTF_8);
    keystore = Files.readString(root.resolve("docs/dev/keystore.md"), StandardCharsets.UTF_8);
    readme = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8);
    audit = Files.readString(root.resolve("docs/dev/audit.md"), StandardCharsets.UTF_8);
  }

  private static String section(String document, String heading) {
    int start = document.indexOf("\n## " + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    int end = document.indexOf("\n## ", start + 4);
    return end < 0 ? document.substring(start) : document.substring(start, end);
  }

  private static String subsection(String document, String heading) {
    int start = document.indexOf("\n### " + heading + "\n");
    assertThat(start).as("subsection " + heading).isNotNegative();
    int end = document.indexOf("\n##", start + 5);
    return end < 0 ? document.substring(start) : document.substring(start, end);
  }

  @Test
  void jobPerEnvironmentWithTheTwoBootstrapFunctions() {
    assertThat(section(guide, "Job por ambiente"))
        .contains("`production`", "`sandbox`", "`checkpoints/{ambiente}/`", "`worker`")
        .contains("`@SchedulerLock`", "`list_advanced_heads(p_environment)`")
        .contains("`event_hash_at(p_environment, p_scope_type[], p_scope_id[], p_seq[])`")
        .contains("10.000", "`AT006`", "`42501`");
  }

  /** Fora do modo local, o worker não sobe sem a WORM nem sem a TSA, e nada desliga a âncora. */
  @Test
  void outsideTheLocalModeTheWorkerDoesNotStartWithoutBothPorts() {
    String job = section(guide, "Job por ambiente");
    assertThat(job)
        .contains("Fora do modo local, o `worker` não sobe sem as duas portas")
        .contains("`okei.worm.provider.production.bucket`", "`okei.worm.provider.sandbox.bucket`")
        .contains("sem trazer valor", "Não há propriedade que desligue a âncora nem as lápides");
    assertThat(guide)
        .doesNotContain("o `worker` sobe sem o job; até haver o adaptador")
        .doesNotContain("Até o adaptador do provedor existir");
  }

  /** Onde mora a recusa, o que ela confere e o limite de quem controla a implantação. */
  @Test
  void theRefusalToStartIsOutsideTheAutoConfigurationAndItsLimitIsDeclared() {
    assertThat(section(guide, "Job por ambiente"))
        .contains("`WorkerStartupConfiguration`", "`spring.autoconfigure.exclude` não a desliga")
        .contains(
            "`WormPort`",
            "`TimestampPort`",
            "`AnchorJob`",
            "`AnchorConferenceJob`",
            "`KeyDestruction`",
            "`TombstoneUnion`",
            "`DestructionVerifier`",
            "`KeyMaintenanceSchedules`",
            "`MainTriggerGuardJob`")
        .contains("parar o `worker` ou trocar o artefato", "lacuna e alerta, sem ser impedido");
  }

  /** Uma linha por propriedade, com o piso e o teto, e o que a recusa não cobre. */
  @Test
  void limitsOfTheSecuritySchedules() {
    String limits = subsection(guide, "Limites dos agendamentos de segurança");
    assertThat(limits.lines().filter(line -> line.startsWith("| `okei.")))
        .satisfiesExactly(
            line -> assertThat(line).contains("`okei.audit.anchor.interval` | 10 s | 1 min |"),
            line ->
                assertThat(line)
                    .contains("`okei.audit.anchor.lock-at-most-for` | acima do prazo da rodada")
                    .endsWith("| 15 min |"),
            line ->
                assertThat(line)
                    .contains("`okei.audit.anchor.conference-interval` | 1 h | 1 dia |"),
            line ->
                assertThat(line)
                    .contains("`okei.audit.anchor.conference-lock-at-most-for`")
                    .endsWith("| 2 h |"),
            line ->
                assertThat(line)
                    .contains("`okei.audit.verify.gap-limit`")
                    .endsWith("| 1 h 15 min |"),
            line ->
                assertThat(line)
                    .contains("`okei.audit.verify.max-stamp-delay`")
                    .endsWith("| 5 min |"),
            line ->
                assertThat(line).contains("`okei.keystore.rewrite.retry-interval` | 1 min | 1 h |"),
            line ->
                assertThat(line).contains("`okei.keystore.rewrite.lock-timeout` | 1 ms | 5 s |"),
            line -> assertThat(line).contains("`okei.main-trigger-guard.interval` | 1 h | 1 dia |"),
            line ->
                assertThat(line)
                    .contains("`okei.security.control.startup-retry-interval` | 1 min | 1 h |"),
            line ->
                assertThat(line)
                    .contains("`okei.keystore.rewrite.cron`")
                    .endsWith("| 1 h entre dois disparos |"),
            line ->
                assertThat(line)
                    .contains("`okei.privacy.destruction-verifier.cron`")
                    .endsWith("| 1 dia entre dois disparos |"));
    assertThat(limits)
        .contains("fora do modo local", "sem o valor configurado", "conta em milissegundos")
        .contains("No modo local os valores são livres, e só o `worker` tem essa recusa")
        .contains("Ela cobre a configuração", "O controle parado por outra causa")
        .contains("366 dias seguintes à subida", "o intervalo da subida ao primeiro disparo")
        .contains("`okei.jobs.poll-interval` e `okei.jobs.lease` ainda não têm limite");
  }

  @Test
  void providerAdapterPropertiesBucketsAndPermissions() {
    assertThat(section(guide, "WORM do provedor"))
        .contains(
            "`okei.worm.provider.endpoint`",
            "`okei.worm.provider.region`",
            "`okei.worm.provider.access-key`",
            "`okei.worm.provider.secret-key`",
            "`okei.worm.provider.production.bucket`",
            "`okei.worm.provider.sandbox.bucket`",
            "`okei.worm.provider.write-mode`",
            "`okei.worm.provider.path-style-access`",
            "`okei.worm.provider.connect-timeout`",
            "`okei.worm.provider.read-timeout`",
            "`okei.worm.provider.read-attempts`")
        .contains("Object Lock", "segundo segmento", "maior ou igual à maior retenção")
        .contains("não manda modo nem data de retenção", "`checkpoints/` e `tombstones/`")
        .contains(
            "`s3:PutObject`",
            "`s3:GetObjectVersion`",
            "`s3:ListBucketVersions`",
            "`s3:GetObjectRetention`",
            "`s3:GetBucketObjectLockConfiguration`")
        .contains("simulação em diretório continua só no modo local");
  }

  @Test
  void providerAdapterWriteModesFailuresAndDeleteMarker() {
    assertThat(section(guide, "WORM do provedor"))
        .contains("escrita condicional", "`conditional`", "`unconditional`", "Não há valor padrão")
        .contains(
            "Nos dois modos, depois de gravar, o adaptador lista as versões",
            "Também nos dois modos")
        .contains("não é repetida automaticamente", "`anchor_restored_from_worm`", "sem ataque")
        .contains("marcador de exclusão", "sem a chave", "compliance")
        .contains("ao mesmo tempo", "fora da fila", "`anchor_extra_version`")
        .contains(
            "depois do carimbo e logo antes da gravação",
            "já aparece na listagem",
            "ou que a aceita e a ignora em silêncio")
        .contains("Se essa listagem falha, nada é gravado", "estreita a corrida sem fechá-la")
        .contains("listam a chave vazia ao mesmo tempo gravam as duas");
  }

  /** Os textos valem para qualquer provedor S3: nem nome de provedor nem de região. */
  @Test
  void theGuidesNameNoProviderAndNoRegion() {
    Map<String, String> documents =
        Map.of("anchor.md", guide, "keystore.md", keystore, "README.md", readme);
    documents.forEach((name, text) -> {
      String checked = TOOLS.matcher(text).replaceAll("");
      assertThat(NAMED_PROVIDER.matcher(checked).results().map(MatchResult::group))
          .as(name)
          .isEmpty();
      assertThat(NAMED_REGION.matcher(checked).results().map(MatchResult::group))
          .as(name)
          .isEmpty();
    });
  }

  /** O resultado da sonda com a versão da imagem, e o provedor sem afirmação de que funciona. */
  @Test
  void probeResultAndWhatIsNotVerifiedOnTheProvider() throws IOException {
    String provider = section(guide, "WORM do provedor");
    assertThat(provider)
        .contains("`chrislusf/seaweedfs:4.57`", "`ObjectLockProbe`", "| a |", "| i |")
        .contains(
            "Object Lock e escrita condicional no provedor de produção: não verificado",
            "`okei.probe.s3.path-style-access`",
            "`atende`",
            "`diverge`",
            "`não atende`")
        .contains("os itens (a), (b), (c), (f), (g) e (i) precisam dar `atende`")
        .contains("bloqueados até o fim da retenção e não podem ser apagados")
        .contains("`SimulatedS3`", "Não prova o modo compliance");
    assertThat(provider.replaceAll("(?i)não verificado", ""))
        .doesNotContainPattern("(?i)provedor[^.\\n]{0,40}\\bverificad[oa]");
  }

  @Test
  void fullVerificationAgainstTheWorm() {
    assertThat(section(guide, "Verificação completa contra a WORM"))
        .contains("`checkpoints/{ambiente}/`", "nos dois sentidos", "versão mais antiga")
        .contains(
            "`WORM_KEY_MISSING`",
            "`CHECKPOINT_MISSING_IN_DATABASE`",
            "`CHECKPOINT_DIFFERS_FROM_WORM`",
            "`CHECKPOINT_MISSING_IN_WORM`",
            "`WORM_EXTRA_VERSION`",
            "`WORM_NOT_COMPLIANT`",
            "`STAMP_UNTRUSTED_TSA`",
            "`STAMP_INVALID_SIGNATURE`",
            "`STAMP_INVALID_TSA_CERTIFICATE`")
        .contains("`StoredTimestampCheck`", "sem rede", "`WITH_WORM`")
        .contains(
            "`stamp_signature_checked: true`", "sem `not_covered`", "`STAMP_FROM_ANOTHER_KEY`")
        .contains("TSA de teste", "`production`", "revogação");
  }

  @Test
  void dailyConference() {
    assertThat(section(guide, "Conferência diária"))
        .contains("`audit-anchor-conference`", "`okei.audit.anchor.conference-interval`")
        .contains(
            "`anchor_extra_version`",
            "`anchor_divergence`",
            "`anchor_gap`",
            "`worm_not_compliant`",
            "`checkpoint_differs`",
            "`database_ahead`")
        .contains(
            "desde a conferência anterior", "1 h 15 min", "só no ambiente", "Não chama a TSA");
  }

  /** A regra da marca e o que só a verificação completa ou uma instância nova percebem. */
  @Test
  void markOfTheDailyConferenceAndWhatItDoesNotSee() {
    assertThat(section(guide, "Conferência diária"))
        .contains("marca", "sem divergência de conteúdo", "reconhecer")
        .contains(
            "linha de checkpoint apagada",
            "chave segue na WORM",
            "só a verificação completa",
            "`CHECKPOINT_MISSING_IN_DATABASE`")
        .contains("abaixo da marca", "instância nova");
  }

  @Test
  void complianceModeAtStartAndOnRead() {
    assertThat(section(guide, "Modo compliance"))
        .contains("`retention(chave, versão)`", "`bucketLock(WormEnvironment)`")
        .contains("`okei.worm.minimum-retention`", "`WorkerStartupCheck`")
        .contains(
            "`no_object_lock`",
            "`governance_mode`",
            "`short_retention`",
            "`simulated_outside_local_mode`")
        .contains("`production`", "`sandbox`", "`SIMULATED`", "`LocalEnvironmentGuard`");
  }

  @Test
  void periodicityWithAdvancedHeadsAndTheHeartbeat() {
    assertThat(section(guide, "Periodicidade"))
        .contains("5 minutos", "1 hora", "batimento", "`SHA-256(\"\")`", "288")
        .contains(
            "`okei.audit.anchor.interval`",
            "`okei.audit.anchor.lock-at-most-for`",
            "`okei.audit.anchor.worm-timeout`",
            "`okei.tsa.connect-timeout`",
            "`okei.tsa.read-timeout`");
  }

  @Test
  void checkpointHeaderStampAndObject() {
    assertThat(section(guide, "Checkpoint"))
        .contains("`environment`", "`prev_checkpoint_hash`", "`checkpoint_hash = SHA-256(JCS(")
        .contains("tsa_token", "Base64", "20 dígitos", "openssl ts -verify", "Verification: OK");
  }

  @Test
  void wormBeforeTheDatabaseAndTheJobOutsideTheQueue() {
    assertThat(section(guide, "Ordem: WORM antes do banco"))
        .contains("só se a chave não existir", "escrita condicional", "`KEY_TAKEN`")
        .contains("`TimestampUnavailableException`", "`InvalidTimestampException`")
        .contains("não passa pela fila de jobs", "três fases", "`JobRunner`")
        .contains("Nenhuma transação do banco fica aberta");
  }

  @Test
  void previousFromTheWormAndThePartialCheck() {
    assertThat(section(guide, "O anterior vem da WORM"))
        .contains(
            "`anchor_restored_from_worm`",
            "`anchor_divergence`",
            "`anchor_extra_version`",
            "versão mais antiga")
        .contains("parcial", "`HASH_MISMATCH`", "`ANCHORED_HEAD_MISMATCH`", "verificação completa");
  }

  @Test
  void persistentHaltAndHowItIsAcknowledged() {
    String halt = section(guide, "Parada persistente");
    assertThat(halt)
        .contains("`audit_anchor_halt`", "`audit_anchor_halt_ack`", "operador", "runbook")
        .contains("outra instância", "reinício", "não para o outro", "parada nova")
        .contains("duas paradas pendentes", "reconhece todas as paradas pendentes")
        .contains(
            "Com mais de uma versão na última chave, o reconhecimento não destrava o ambiente",
            "Nenhum comando de hoje libera a âncora desse ambiente")
        .contains(
            "`checkpoint_differs`",
            "`checkpoints_missing`",
            "`database_ahead`",
            "`restored_leaf_mismatch`",
            "`extra_version`",
            "`worm_object_invalid`");
    assertThat(section(guide, "Tabelas e papéis"))
        .contains("`audit_checkpoint_immutable`", "`AT005`", "o dono desliga o gatilho");
  }

  @Test
  void alertsAndMetrics() {
    assertThat(section(guide, "Alertas e métricas"))
        .contains("`okei.anchor.alerts`", "`okei.anchor.halted`", "`alert`", "`environment`")
        .contains(
            "`anchor_gap`",
            "`anchor_divergence`",
            "`anchor_extra_version`",
            "`anchor_restored_from_worm`")
        .contains("nunca o objeto, o carimbo, os escopos, a chave da WORM");
  }

  /** Os cinco controles, os rótulos, o valor depois da subida e a regra do alerta de fora. */
  @Test
  void lastSuccessOfEachControlAndTheRuleOfTheAlertEvaluatedOutsideTheJob() {
    String controls = subsection(guide, "Última execução concluída de cada controle");
    assertThat(controls.lines().filter(line -> line.contains(".last.success` |")))
        .satisfiesExactly(
            line ->
                assertThat(line)
                    .contains("`okei.anchor.checkpoint.last.success` | `environment` |")
                    .contains("batimento", "`created_at` do último checkpoint"),
            line ->
                assertThat(line)
                    .contains("`okei.anchor.conference.last.success` | `environment` |")
                    .endsWith("O `concluded_at` do ambiente na `control_run` |"),
            line ->
                assertThat(line)
                    .contains("`okei.keystore.rewrite.round.last.success` | nenhum |")
                    .contains("última partição da rodada do dia"),
            line ->
                assertThat(line)
                    .contains("`okei.keystore.wal.cycle.last.success` | nenhum |")
                    .contains("`succeeded_at`"),
            line ->
                assertThat(line)
                    .contains("`okei.privacy.destruction.verifier.last.success` | nenhum |")
                    .contains("verificação agendada")
                    .endsWith("O `concluded_at` na `control_run` |"));
    assertThat(controls)
        .contains("`security_control_stale`", "`control`", "`environment`", "fora do `worker`")
        .contains("`process.start.time`", "`worker_restart_loop`", "mais de 3 mudanças")
        .contains("1 h 15 min para o checkpoint", "27 h para a conferência e o verificador")
        .contains("24 h para a reescrita e o ciclo de WAL", "mais de 15 min")
        .contains("nunca vale zero", "ainda não está configurado", "o maior valor entre elas")
        .contains("`anchor_gap`", "`keystore_wal_cycle_overdue`", "continuam como estão")
        .contains(
            "`okei.security.control.clock.anomaly`", "Nenhuma dessas séries publica um instante")
        .contains("`keystore_rewrite`", "`keystore_wal_cycle`", "`destruction_verifier`")
        .contains("a âncora não grava outro checkpoint até a data")
        .contains("A tolerância é de 1 minuto, fixa no código", "até 1 minuto à frente vale agora")
        .contains("conferida e solta com a hora do banco, com a sessão em UTC")
        .contains("a tabela `shedlock` não recebe instante da aplicação");
    assertThat(readme).contains("A trava do ShedLock usa a hora do banco");
  }

  /** A tabela, quem põe o instante, quem não grava e a regra da primeira rodada da subida. */
  @Test
  void recordedConclusionAndTheFirstRunAfterTheStart() {
    String runs = subsection(guide, "Conclusão gravada e primeira rodada depois da subida");
    assertThat(runs)
        .contains("| `control` |", "| `environment` |", "| `concluded_at` |", "| `conclusions` |")
        .contains("`anchor_conference`", "`destruction_verifier`", "`all`", "sem tenant")
        .contains("`control_run_database_time`", "com a hora do banco", "`CR001`", "`CR002`")
        .contains("`control_run_no_removal`", "`CR003`", "a conclusão seguinte a corrige")
        .contains("A verificação rodada à mão", "não grava nem mexe na série")
        .contains("sem conclusão gravada", "roda na hora", "espera só o que falta do intervalo")
        .contains("O tempo decorrido é calculado pelo banco", "mesma trava do ShedLock")
        .contains("duas subidas juntas dão uma execução só")
        .contains("não segura nem derruba a subida", "se repete a cada 15 minutos")
        .contains("`okei.security.control.startup-retry-interval`", "`result=retry_scheduled`")
        .contains("até a contagem `conclusions` passar da que a subida leu", "para sem rodar")
        .contains("O agendamento normal não muda com a repetição")
        .doesNotContain("é tentada uma vez só", "o operador precisa cortá-la")
        .contains("espera por até 10 segundos", "é uma queda")
        .contains("confere em execução a definição dos dois gatilhos", "não é apontada")
        .contains("Não há propriedade que desligue a rodada da subida");
    assertThat(section(guide, "Tabelas e papéis")).contains("| `control_run` | `SELECT`");
    assertThat(subsection(guide, "Última execução concluída de cada controle"))
        .contains("a idade é a da conclusão gravada, que atravessa o reinício")
        .doesNotContain("Há um caso que nem a série", "faltam depois de toda subida");
    assertThat(section(keystore, "Verificador de destruição"))
        .contains("`control_run`", "não grava conclusão nem mexe no gauge");
    assertThat(readme).contains("`V23__control_run.sql`");
  }

  /** Os casos de trava presa, o pior tempo de cada um e o corte à mão, só para defeito. */
  @Test
  void stuckLockAndTheWorstTimeWithoutRunning() {
    assertThat(subsection(guide, "Trava presa e o pior tempo sem rodar"))
        .contains("em até 1 h 15 min na conferência e 45 min no verificador")
        .contains("Relógio do banco adiantado e depois corrigido", "uma tentativa única")
        .contains("para o caso de um defeito impedir o corte", "scheduler lock limit failed")
        .doesNotContain("Não há teto", "48 horas", "Pare as antigas")
        .contains("com o papel `app_worker`", "o `app_ops` não tem", "`SELECT now()`")
        .contains("name = 'audit-anchor-conference'", "name = 'destruction-verifier'")
        .contains("`okei.audit.anchor.conference-lock-at-most-for`", "e não até agora")
        .contains("`UPDATE 1`", "`UPDATE 0`", "reinicie o `worker`");
    assertThat(guide)
        .contains("a tentativa seguinte corta para o teto da tarefa")
        .doesNotContain("O relógio do próprio banco adiantado prende")
        .doesNotContain("A trava das tarefas agendadas não para com isso");
  }

  @Test
  void whatTheSimulationDoesNotProveAndTheAcceptedRisks() {
    assertThat(section(guide, "O que a simulação não prova"))
        .contains("diretório", "quem tem o sistema de arquivos", "escrita condicional do provedor")
        .contains("modo compliance", "`.okei-local/worm`", "`docker compose down -v`")
        .contains("a retenção de cada versão", "duplo da `WormPort`", "staging");
    assertThat(section(guide, "Riscos aceitos"))
        .contains("Janela sem âncora", "5 minutos", "Origem do evento", "Interrupção da âncora")
        .contains("quem controla o provedor da WORM e a conta");
    assertThat(guide).doesNotContain("chegam depois");
  }

  @Test
  void readmeAndTheTrailGuidePointToTheGuide() {
    assertThat(readme).contains("docs/dev/anchor.md", "V15__anchor_checkpoint_job.sql");
    assertThat(audit).contains("docs/dev/anchor.md");
  }
}
