package io.github.okeimind.notifications.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** O guia das notificações descreve a porta, o conteúdo, o envio e as recusas de subida. */
class NotificationDocsTest {

  private static String guide;
  private static String readme;

  @BeforeAll
  static void readGuides() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    guide = Files.readString(root.resolve("docs/dev/notificacoes.md"), StandardCharsets.UTF_8);
    readme = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8);
  }

  private static String section(String heading) {
    int start = guide.indexOf("\n## " + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    int end = guide.indexOf("\n## ", start + 4);
    return end < 0 ? guide.substring(start) : guide.substring(start, end);
  }

  @Test
  void saysThatNoRealProviderIsCalled() {
    assertThat(guide.substring(0, guide.indexOf("\n## ")))
        .contains("nenhum provedor real", "só a uma caixa de teste", "o código de uso único");
  }

  @Test
  void describesThePortTheStatesAndTheExceptions() {
    assertThat(section("A porta"))
        .contains("`NotificationPort`", "`Accepted`", "Não quer dizer que ela foi entregue")
        .contains("`NotificationRejectedException`", "`NotificationUnavailableException`")
        .contains("em `sent` e termina", "em `failed` e termina", "volta à fila com o backoff")
        .contains("não têm mensagem nem causa", "`reveal()`")
        .contains("`deadline()` é a soma dos prazos", "ela não é um teto", "passa da soma");
  }

  @Test
  void listsWhatEachSinkReceivesAndDoesNot() {
    assertThat(section("O que cada mensagem leva"))
        .contains("| Canal | O sink recebe | O sink não recebe |")
        .contains("O código, o nome da plataforma e o telefone mascarado")
        .contains(
            "Link ou URL, telefone em claro, nome do signatário, do documento ou do envelope,"
                + " identificador interno")
        .contains("o endereço do destinatário, que o SMTP exige")
        .contains("Link ou URL, nome do documento ou do envelope, outro dado do signatário")
        .contains("imagem remota, pixel de abertura, rastreador de clique")
        .contains("parâmetro fora da lista do modelo", "`http`, `www.`, nome de domínio");
  }

  @Test
  void saysWhichAddressesAreRefused() {
    assertThat(section("O que cada mensagem leva"))
        .contains("letra fora do ASCII, no nome ou no domínio", "em todo adaptador")
        .contains("a caixa de outra pessoa", "dois pontos seguidos");
  }

  /** O pior caso, com o número e o limite, e as três formas de chegar a ele. */
  @Test
  void saysHowManyMessagesOneSendMayProduce() {
    assertThat(section("O envio"))
        .contains("uma mensagem por tentativa do job", "só o último código vale")
        .contains("o menor entre `okei.jobs.max-attempts`, de 8 se nada o mudar")
        .contains("`maxAttempts()` da fonte")
        .contains("- a resposta se perde depois que o texto foi enviado")
        .contains("Se o aceite chegou e a conexão caiu depois, a mensagem conta como aceita")
        .contains("- o worker cai, ou o lease vence", "- a terceira fase falha");
  }

  @Test
  void describesTheThreePhasesOfTheSend() {
    assertThat(section("O envio"))
        .contains("`notifications.send_otp`", "`docs/dev/jobs.md`")
        .contains("`NotificationContentSource`", "sem transação e sem conexão do banco")
        .contains("O `payload` do job leva só ids", "com outro código")
        .contains("não leva a mensagem para o outro canal");
  }

  @Test
  void describesTheTableAndTheRepeatedIdentifier() {
    assertThat(section("O envio"))
        .contains("`V24__notification.sql`", "gravada na transação que conclui o job")
        .contains("| `sent` | O provedor aceitou a mensagem. A linha tem `provider_message_id` |")
        .contains("| `failed` | O provedor recusou em definitivo |")
        .contains("Nada grava este estado nesta versão", "Não existe estado pendente")
        .contains("o código, o texto e a mensagem de erro do provedor não têm coluna")
        .contains("o job termina em `failed`, sem outro envio e sem linha");
    assertThat(readme).contains("`V24__notification.sql`");
  }

  @Test
  void describesTheWorkerWithoutTheHandler() {
    assertThat(section("O envio"))
        .contains("os jobs ficam na fila", "`WARN` na subida")
        .contains("`okei.notifications.handler.registered`", "em 0", "fica em 1")
        .contains("`api`, `validator` e `seal` não têm o tratador, o aviso nem o gauge");
  }

  @Test
  void describesTheLogAndTheMetric() {
    assertThat(section("Log e métrica"))
        .contains("a classe da falha", "traz o destino, nem mascarado, o código")
        .contains("`org.eclipse.angus.mail`", "fica em `WARN`", "Não baixe esse nível")
        .contains("`org.postgresql`", "o valor de cada parâmetro")
        .contains("sai antes do `COMMIT` da terceira fase", "O que vale é a tabela")
        .contains("`okei.notifications.sent`", "`accepted`, `rejected`, `unavailable`");
  }

  @Test
  void describesTheIntegrationSinkAndTheRefusals() {
    assertThat(section("Os sinks"))
        .contains("`LocalEmailSink`", "`LocalSmsSink`", "`IntegrationSink`")
        .contains("Ele não liga o modo local")
        .contains("`okei.notifications.integration-sink.enabled`")
        .contains("`okei.notifications.integration-sink.host`")
        .contains("`okei.notifications.integration-sink.port`")
        .contains("| `local`, `test` | Sobe | Aceita, mas quem sobe é o sink local | Recusado |")
        .contains("| `integration` | Recusado | Sobe | Recusado |")
        .contains("| `staging`, `production` | Recusado | Recusado | Aceito |")
        .contains("| Outro nome, ou ausente | A subida é recusada |")
        .contains("`INTEGRATION`", "a lista de nomes é fechada")
        .contains("não repete o valor", "`@ProviderAdapter`")
        .contains("devolve `NotificationPort` esconde a anotação")
        .contains("recusa toda porta que não é um dos sinks, com ou sem a anotação");
  }

  @Test
  void readmePointsToTheGuide() {
    assertThat(readme).contains("docs/dev/notificacoes.md", "`NotificationPort`");
  }
}
