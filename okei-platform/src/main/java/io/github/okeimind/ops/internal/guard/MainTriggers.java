package io.github.okeimind.ops.internal.guard;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Gatilhos esperados no esquema {@code public} do banco principal e as funções deles, como as
 * migrações os criam. Lista fixa, contra a qual a {@link MainTriggerGuard} compara o catálogo.
 *
 * <p>A migração que cria, muda ou tira um gatilho acrescenta, muda ou tira a linha dele aqui e no
 * teste, no mesmo commit. O rótulo da tabela na métrica e no log sai desta lista.
 */
public final class MainTriggers {

  /**
   * Um gatilho como a conferência o compara.
   *
   * @param table tabela de {@code public}, que é também o rótulo dos achados
   * @param firing momento, nível e eventos, na ordem {@code INSERT DELETE UPDATE TRUNCATE}; {@code
   *     CONSTRAINT} na frente do gatilho de restrição, e no fim {@code DEFERRABLE}, {@code
   *     INITIALLY DEFERRED} e {@code CONDITIONAL}, este com {@code WHEN}, colunas ou argumentos
   * @param function esquema, nome e tipos dos argumentos da função
   * @param enabled {@code tgenabled}: {@code O} dispara na sessão comum; {@code D} está desligado e
   *     {@code R} só dispara em réplica
   */
  public record Trigger(
      String table, String name, String firing, String function, String enabled) {}

  /**
   * A função de um gatilho, ou uma função de {@code public} que ela chama.
   *
   * @param signature nome e tipos dos argumentos, sem o esquema
   * @param definitionSha256 SHA-256, em UTF-8, da saída de {@code pg_get_functiondef}: nomes,
   *     modos, tipos e padrões dos parâmetros, retorno, linguagem, volatilidade, {@code STRICT},
   *     {@code LEAKPROOF}, paralelismo, custo, {@code SECURITY}, ajustes e corpo
   * @param definer {@code SECURITY DEFINER}
   * @param config {@code proconfig}, na forma em que o catálogo o guarda
   * @param owner o dono, que a definição não traz
   */
  public record Function(
      String signature,
      String definitionSha256,
      boolean definer,
      List<String> config,
      String owner) {

    /** O nome sem os argumentos. */
    public String name() {
      return signature.substring(0, signature.indexOf('('));
    }
  }

  private static final String ROW_WRITE = "BEFORE ROW INSERT UPDATE";
  private static final String ROW_INSERT = "BEFORE ROW INSERT";
  private static final String ROW_CHANGE = "BEFORE ROW DELETE UPDATE";
  private static final String TRUNCATE = "BEFORE STATEMENT TRUNCATE";

  /** Os gatilhos, por tabela. */
  public static final Set<Trigger> TRIGGERS =
      Set.of(
          // Envelopes
          trigger("envelope", "envelope_guard", ROW_WRITE, "envelope_guard"),
          trigger("document", "document_guard", ROW_WRITE, "document_guard"),
          trigger("document", "document_insert_guard", ROW_INSERT, "envelope_content_insert_guard"),
          trigger("signer", "signer_guard", ROW_WRITE, "signer_guard"),
          trigger("signer", "signer_insert_guard", ROW_INSERT, "envelope_content_insert_guard"),
          trigger("signing_link", "signing_link_guard", ROW_WRITE, "signing_link_guard"),
          trigger(
              "signature_field",
              "signature_field_insert_guard",
              ROW_INSERT,
              "signature_field_insert_guard"),
          trigger("file", "file_guard", "BEFORE ROW UPDATE", "file_guard"),
          // Credenciais da API
          trigger(
              "api_credential",
              "api_credential_revocation_guard",
              "BEFORE ROW UPDATE",
              "api_credential_revocation_guard"),
          // Notificações
          trigger(
              "notification", "notification_insert_guard", ROW_INSERT, "notification_insert_guard"),
          // Trilha encadeada
          trigger("audit_event", "audit_event_immutable", ROW_CHANGE, "audit_event_immutable"),
          trigger(
              "audit_event", "audit_event_immutable_truncate", TRUNCATE, "audit_event_immutable"),
          trigger("audit_event", "audit_event_chains", ROW_INSERT, "audit_event_chains"),
          trigger(
              "audit_event",
              "audit_event_head_covers",
              "CONSTRAINT AFTER ROW INSERT DEFERRABLE INITIALLY DEFERRED",
              "audit_event_head_covers"),
          trigger(
              "audit_chain",
              "audit_chain_guard",
              "BEFORE ROW INSERT DELETE UPDATE",
              "audit_chain_guard"),
          trigger("audit_chain", "audit_chain_guard_truncate", TRUNCATE, "audit_chain_guard"),
          // Checkpoint e parada da âncora
          trigger(
              "audit_checkpoint",
              "audit_checkpoint_immutable",
              ROW_CHANGE,
              "audit_checkpoint_immutable"),
          trigger(
              "audit_checkpoint",
              "audit_checkpoint_immutable_truncate",
              TRUNCATE,
              "audit_checkpoint_immutable"),
          trigger(
              "audit_checkpoint_leaf",
              "audit_checkpoint_leaf_immutable",
              ROW_CHANGE,
              "audit_checkpoint_immutable"),
          trigger(
              "audit_checkpoint_leaf",
              "audit_checkpoint_leaf_immutable_truncate",
              TRUNCATE,
              "audit_checkpoint_immutable"),
          trigger(
              "audit_anchor_halt",
              "audit_anchor_halt_immutable",
              ROW_CHANGE,
              "audit_anchor_halt_immutable"),
          trigger(
              "audit_anchor_halt",
              "audit_anchor_halt_immutable_truncate",
              TRUNCATE,
              "audit_anchor_halt_immutable"),
          trigger(
              "audit_anchor_halt_ack",
              "audit_anchor_halt_ack_immutable",
              ROW_CHANGE,
              "audit_anchor_halt_immutable"),
          trigger(
              "audit_anchor_halt_ack",
              "audit_anchor_halt_ack_immutable_truncate",
              TRUNCATE,
              "audit_anchor_halt_immutable"),
          // Outbox
          trigger(
              "outbox_event",
              "outbox_event_has_trail",
              "AFTER ROW INSERT",
              "outbox_event_has_trail"),
          // Conclusão dos controles periódicos
          trigger(
              "control_run", "control_run_database_time", ROW_WRITE, "control_run_database_time"),
          trigger(
              "control_run",
              "control_run_no_removal",
              "BEFORE STATEMENT DELETE TRUNCATE",
              "control_run_no_removal"));

  /** As funções dos gatilhos e as que elas chamam, uma vez cada. */
  public static final Set<Function> FUNCTIONS =
      Set.of(
          function(
              "envelope_guard", "2cb24b0834d7ed8ef81114b1c53871f85a2e44de8597f6e7c287b1e4e45e3391"),
          function(
              "document_guard", "f48f64f69a2b1340955bb0b20c9470eb1f937eb392400ce3090367283f5465da"),
          function(
              "signer_guard", "c3937572bc52473b21d794a2be08de108faf53a93e184e3b935e276221f2097b"),
          function(
              "signing_link_guard",
              "81e948332273fba0db9d622823d277f9554737f9e35c5cc5577828111583d321"),
          function(
              "envelope_content_insert_guard",
              "77adcf6088e27689665bc2cdffc8499ed3f699e2ca6745e06e760547e7493a95"),
          function(
              "signature_field_insert_guard",
              "c4e762c4b8d9c5a1339e5f9579a0a83827c509293ced266179d4424101f2b4cd"),
          function(
              "file_guard", "482c06705f1134a10fc9fa46cdd28e9c26a0d8a2a40641d49313ce4643e690db"),
          function(
              "audit_event_immutable",
              "8953684da00b8a5be401fb5329e715052aac176374849a14733ca8132c5f4daa"),
          function(
              "audit_event_chains",
              "6076f8dcd9262787c8f4954d2066b925d43a01eeb199fed787058348e9ff8e9e"),
          function(
              "audit_event_head_covers",
              "73e5f05425cd3204ae0ac0e9a8dd87bfa7e677279335f76d9505284749844fab"),
          function(
              "audit_chain_guard",
              "d1182db0180c7b2ca279c017e673d182f70f230bb59511f068940b5c50a7c90b"),
          function(
              "audit_checkpoint_immutable",
              "18e475cd82711aa480724270efdf9e641cc6b3d87406127905bdc31f238d2e95"),
          function(
              "audit_anchor_halt_immutable",
              "d99b6405a7cbe78fcd428cee7c7244508d622f11fc3c6c42c90940a9c11b285e"),
          function(
              "outbox_event_has_trail",
              "ed47e4bcb33b3a901fd481574cfdaa9505b5fa2abe469c83b0d4a3428c77063e"),
          function(
              "control_run_database_time",
              "b0fcd1d62fe36bb53340a25afbb964420d6b194dc919d14611b21ad379bbc78c"),
          function(
              "control_run_no_removal",
              "9b17b9421f49e6a9bb1b178b3b35b3e6c81b4f1087b385307e3c625b6e2249ae"),
          function(
              "notification_insert_guard",
              "97e67051d79fb34dc690dd9f3e956456e1cf9cb4f625a171a98793eb7002ca55"),
          function(
              "api_credential_revocation_guard",
              "75adea2548a6b997bb54ea9bd7a6b3c5e3ed4a231bf7f7cfd67d36b6148399d5"),
          // Chamada pelas funções dos gatilhos
          called(
              "status_transition_allowed(text, text, text)",
              "632b1d12fda410b3e9ae02573bf613a2ff8040dcf16a2cfad4d272e565779736"));

  /**
   * Quem chama quem: o nome da função da lista e os das funções de {@code public} que o corpo dela
   * chama. O banco não guarda a chamada feita dentro de um corpo em texto, e por isso ela fica
   * escrita; o teste que lê o catálogo a procura nos corpos.
   */
  static final Map<String, Set<String>> CALLS =
      Map.of(
          "envelope_guard", Set.of("status_transition_allowed"),
          "document_guard", Set.of("status_transition_allowed"),
          "signer_guard", Set.of("status_transition_allowed"),
          "signing_link_guard", Set.of("status_transition_allowed"));

  /** As tabelas com gatilho na lista, em ordem: os rótulos possíveis de um achado. */
  static final Set<String> TABLES =
      TRIGGERS.stream().map(Trigger::table).collect(Collectors.toCollection(TreeSet::new));

  private MainTriggers() {}

  /** Todos disparam na sessão comum ({@code O}), como o {@code CREATE TRIGGER} os deixa. */
  private static Trigger trigger(String table, String name, String firing, String function) {
    return new Trigger(table, name, firing, signature(function), "O");
  }

  /** A função de um gatilho nunca tem argumentos. */
  private static Function function(String name, String definitionSha256) {
    return called(name + "()", definitionSha256);
  }

  /** Todas são {@code SECURITY INVOKER} do dono das tabelas, com o {@code search_path} fixo. */
  private static Function called(String signature, String definitionSha256) {
    return new Function(
        signature,
        definitionSha256,
        false,
        List.of("search_path=pg_catalog, pg_temp"),
        "app_migrator");
  }

  /** A função de {@code public} sem argumentos, como a conferência a lê do gatilho. */
  static String signature(String function) {
    return "public." + function + "()";
  }

  /** Os nomes das funções que o gatilho executa: a dele e as que ela chama, em qualquer salto. */
  static Set<String> executedBy(Trigger trigger) {
    String function = trigger.function();
    Set<String> executed = new TreeSet<>();
    Deque<String> pending = new ArrayDeque<>();
    pending.add(function.substring(function.indexOf('.') + 1, function.indexOf('(')));
    while (!pending.isEmpty()) {
      String name = pending.remove();
      if (executed.add(name)) {
        pending.addAll(CALLS.getOrDefault(name, Set.of()));
      }
    }
    return executed;
  }
}
