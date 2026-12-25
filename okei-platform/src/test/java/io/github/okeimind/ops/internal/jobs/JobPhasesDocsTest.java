package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave do guia {@code docs/dev/jobs.md}, na seção certa, sem fixar a frase inteira: o que
 * cada fase pode e não pode, o lease e a soma dos prazos, o valor só em memória, o que acontece
 * depois de uma queda, com o limite dos dois valores, o resultado e a falha da chamada, a regra
 * contra a transação suspensa e a regra contra a sincronização de transação. As listas esperadas
 * ficam fixas aqui.
 */
class JobPhasesDocsTest {

  /** Identificador de documento interno, que não entra em guia público. */
  private static final Pattern INTERNAL_ID =
      Pattern.compile("\\b(OKEI-[0-9]|(ADR|FR|NFR|CON|DP|OQ|CRIT|ARCH)[0-9]*-[0-9]|EP-[0-9])");

  /** Provedores conhecidos de nuvem, e-mail e SMS, em ordem alfabética. */
  private static final Pattern NAMED_PROVIDER =
      Pattern.compile(
          "\\b(amazon|aws|azure|brevo|cloudflare|google|infobip|mailgun|mailjet|oracle|postmark"
              + "|resend|sendgrid|sinch|twilio|vonage|zenvia)\\b",
          Pattern.CASE_INSENSITIVE);

  private static String guide;
  private static String readme;

  @BeforeAll
  static void readGuides() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    guide = Files.readString(root.resolve("docs/dev/jobs.md"), StandardCharsets.UTF_8);
    readme = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8);
  }

  private static String section(String document, String heading) {
    int start = document.indexOf("\n## " + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    int end = document.indexOf("\n## ", start + 4);
    return end < 0 ? document.substring(start) : document.substring(start, end);
  }

  @Test
  void modeComesFromTheInterfaceAndExistsOnlyInTheWorker() {
    assertThat(section(guide, "Qual modo usar"))
        .contains("`JobHandler`", "`PhasedJobHandler<V, R>`", "`prepare`, `call` e `apply`")
        .contains("só é aceito no perfil `worker`");
  }

  @Test
  void eachPhaseSaysWhatItMayAndMayNotDo() {
    assertThat(section(guide, "As três fases"))
        .contains("| Pode | Não pode |", "Chamar serviço externo", "Usar o banco, abrir transação")
        .contains("Nenhuma, e nenhuma conexão do pool emprestada")
        .contains("com o token de lease", "`apply` não é chamado e nada é gravado")
        .contains("`job.attempt()`", "O limite de cada tipo é do tratador");
  }

  @Test
  void leaseIsLongerThanTheSumOfTheDeadlines() {
    assertThat(section(guide, "O lease e a soma dos prazos"))
        .contains("`prepareDeadline()`", "`callDeadline()`", "`applyDeadline()`")
        .contains("`okei.jobs.lease`", "maior que a soma dos três", "a aplicação não sobe")
        .contains("o `JobRunner` não interrompe a chamada", "reivindicados um por vez")
        .contains("só é um teto se o cliente tiver prazo total");
  }

  @Test
  void slowCallHoldsTheJobsOfEveryType() {
    assertThat(section(guide, "O lease e a soma dos prazos"))
        .contains("uma thread só na instância, para todos os tipos");
  }

  @Test
  void theOneTimeCodeComesFirstOnlyBetweenPasses() {
    assertThat(section(guide, "A ordem dos tipos"))
        .contains("primeiro `notifications.send_otp`", "ordem alfabética", "`JobTypeOrder`")
        .contains("A ordem vale entre passadas", "espera esse job e o resto do lote dele")
        .contains("Não há concorrência por tipo");
  }

  @Test
  void theStopFinishesWhatFitsAndSaysWhatLosesTheAttempt() {
    assertThat(section(guide, "A parada do worker"))
        .contains("não reivindica mais nada, nos dois modos")
        .contains("`spring.lifecycle.timeout-per-shutdown-phase`", "60 s")
        .contains("ficam com o lease até vencer e perdem a tentativa")
        .contains("continuam `pending`, sem lease")
        .contains("sem gastar a tentativa não existe nesta versão");
  }

  /** Sem queda, a ordem de chegada dos dois valores não diz qual deles vale. */
  @Test
  void validValueMayArriveBeforeTheOtherOne() {
    assertThat(section(guide, "O que acontece depois de uma queda"))
        .contains("também acontece sem queda", "pode chegar antes do que não vale");
  }

  /** O pior caso, com o limite, e a entrega repetida pela resposta que se perdeu. */
  @Test
  void everyAttemptMayDeliverAnotherValue() {
    assertThat(section(guide, "O que acontece depois de uma queda"))
        .contains("tantas entregas quantas tentativas", "Só o último valor vale")
        .contains("o menor entre `okei.jobs.max-attempts`, de 8 se nada o mudar")
        .contains("a resposta do serviço se perder depois de ele aceitar a chamada");
  }

  @Test
  void valueStaysInMemory() {
    assertThat(section(guide, "O valor que só existe em memória"))
        .contains("`EphemeralValue<V>`", "`payload` do job", "log, métrica", "campo do tratador")
        .contains("até o coletor de lixo passar", "quem chama `get()` responde pelo destino");
  }

  /** O limite declarado: a repetição entrega outro valor, e o anterior deixa de valer. */
  @Test
  void crashAfterTheDeliveryLeavesTwoValuesAndOnlyTheLastOneIsValid() {
    assertThat(section(guide, "O que acontece depois de uma queda"))
        .contains("O valor antigo se perdeu com o processo", "Gera um valor novo")
        .contains("recebe dois valores e só o último vale", "limite declarado")
        .contains("`UPDATE ... WHERE status = 'pending'`");
  }

  @Test
  void resultAndFailureOfTheCall() {
    assertThat(section(guide, "Resultado e falha da chamada"))
        .contains("`apply` grava a recusa e o job termina em `done`")
        .contains("volta à fila com o backoff, sem fase 3")
        .contains("`PermanentJobFailureException`", "`failed` na hora");
  }

  @Test
  void suspendedTransactionIsRefusedInAHandler() {
    assertThat(section(guide, "`NOT_SUPPORTED` em tratador"))
        .contains("continua emprestada", "`JobHandlerRuleTest`", "`setPropagationBehavior`")
        .contains("outra classe", "interface injetada", "`@AliasFor`");
  }

  /** O que a regra de build não vê fica escrito, forma por forma. */
  @Test
  void guideListsWhatTheBuildRuleDoesNotSee() {
    assertThat(section(guide, "`NOT_SUPPORTED` em tratador"))
        .contains("a regra não vê", "`Runnable`", "em outra thread", "unbindResource")
        .contains("reflexão", "não recusa a transação que o tratador abre dentro de `call`");
  }

  /** A exceção da segunda fase, com o motivo e o limite dela. */
  @Test
  void keyDestructionIsTheDeclaredExceptionToTheCallWithoutTransaction() {
    assertThat(section(guide, "`NOT_SUPPORTED` em tratador"))
        .contains("`KeyDestruction`", "`docs/dev/keystore.md`", "com a lápide só na WORM")
        .contains("nenhuma transação aberta em `call` envolve a chamada externa");
  }

  /** A proibição, os dois tratadores citados pelo nome e a exceção única, cada um seguro. */
  @Test
  void callOpensNoTransactionAlsoInTheOtpAndInTheSealHandlers() {
    assertThat(section(guide, "`NOT_SUPPORTED` em tratador"))
        .contains("Fora desse caso, `call` não abre transação")
        .contains("vale também para o tratador do OTP e para o do selo")
        .contains("a `KeyDestruction`, na destruição de chave, é a única exceção");
    assertThat(section(guide, "Testes"))
        .contains("Todo tratador novo de três fases tem", "o teste do pool");
  }

  @Test
  void handlerRegistersNoSynchronizationAndTheListHasOneExceptionWithTheReason() {
    assertThat(section(guide, "Sincronização de transação em tratador"))
        .contains("tudo o que ele alcança não registram `TransactionSynchronization`")
        .contains("`afterCompletion` com a mensagem e a causa, fora do `JobRunner`")
        .contains("não põe esse valor em exceção", "`JobHandlerSynchronizationRuleTest`")
        .contains("uma exceção, o `TenantContext`", "só solta e devolve essa marca");
  }

  @Test
  void failureAfterTheCommitGoesThroughTheRunnerAndLeavesOnlyItsClass() {
    assertThat(section(guide, "Sincronização de transação em tratador"))
        .contains("passa pelo `JobRunner`, que registra só a classe da exceção")
        .contains("a mensagem e as causas não vão para o log, para o `last_error`")
        .contains("| Fase 1 | Falha técnica: volta à fila com o backoff, sem chamada")
        .contains("continua assim", "O `Error` sai do laço só com a classe e a pilha")
        .contains("`is done, and something failed after its commit`")
        .contains("Essa linha não pede para repetir o job")
        .contains("`ended with`, com a classe, sai antes de qualquer acesso ao banco")
        .contains("Com o banco sem responder, a segunda demora ou não sai");
  }

  /** O que a regra da sincronização não vê fica escrito, forma por forma. */
  @Test
  void guideListsTheRegistrationsTheBuildRuleDoesNotSee() {
    assertThat(section(guide, "Sincronização de transação em tratador"))
        .contains("a regra não vê", "por reflexão", "dentro de uma biblioteca")
        .contains("- o método com `@EventListener` que registra a sincronização")
        .contains("- o tratador de uma transação só, chamado pela interface `JobHandler`")
        .contains("`Runnable`");
  }

  @Test
  void transactionalEventListenerIsRefusedInAnyClass() {
    assertThat(section(guide, "Sincronização de transação em tratador"))
        .contains("recusa `@TransactionalEventListener` em qualquer classe de produção")
        .contains("implementa `TransactionalApplicationListener`", "a chamada a `forPayload`")
        .contains("vai para o log com a mensagem e a causa");
  }

  /** O que o job da primeira fase guarda depois da falha, e a entrada que perdeu o uso. */
  @Test
  void guideSaysWhatStaysAfterTheFirstCommitAndWhatTheListRefuses() {
    assertThat(section(guide, "Sincronização de transação em tratador"))
        .contains("sem chamada. O que `prepare` gravou fica |")
        .contains("Na fase 1, o job fica com o lease.")
        .contains("A entrada que deixou de registrar é recusada.");
  }

  @Test
  void guideNamesNoProviderAndNoInternalIdentifier() {
    assertThat(INTERNAL_ID.matcher(guide).find()).isFalse();
    assertThat(NAMED_PROVIDER.matcher(guide).find()).isFalse();
  }

  @Test
  void readmePointsToTheGuide() {
    assertThat(section(readme, "Fila de jobs"))
        .contains("`PhasedJobHandler`", "`docs/dev/jobs.md`", "só existe na memória da execução");
  }
}
