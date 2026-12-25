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
   * @param bodySha256 SHA-256 do corpo ({@code prosrc}), em UTF-8
   * @param definer {@code SECURITY DEFINER}
   * @param config {@code proconfig}, na forma em que o catálogo o guarda
   */
  public record Function(
      String signature, String bodySha256, boolean definer, List<String> config, String owner) {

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
              "envelope_guard", "62e40add753e952d21baa83d566d8559ad2349500381fa0698d28811497bf987"),
          function(
              "document_guard", "6f13a1486820c558f5acd915cd1348f6e4e3895616cff3d894594b11898f6397"),
          function(
              "signer_guard", "aa03c45f81ce61ea07da825f8709649b7530102bc383ba4b434dfcbc89c17e51"),
          function(
              "signing_link_guard",
              "01271e89d1c8836fa4763c69ea8f16d93c9d54622538ed57f2c68d0b14299d88"),
          function(
              "envelope_content_insert_guard",
              "d7bfe5c2a5442f288cea93893c6e4ddf71e3d0dbcdfeecef8ade4e9bae6888fe"),
          function(
              "signature_field_insert_guard",
              "ace461adc9dcf292320df3a726000467e5080b860f2c309af9b5f15b143b9105"),
          function(
              "file_guard", "aa583fe22231327136778d3d6d36c9d8b0c5073428e2681e32437774dec76ab9"),
          function(
              "audit_event_immutable",
              "7a7c4f1afcfff4d6a83b76f252b021d3bb4fdabf885c0b78b70ae3d4cc3df237"),
          function(
              "audit_event_chains",
              "5936c9afdeda3a75d172885584336e48262a3a6ce39d6c6d7feaf64a06bf86e1"),
          function(
              "audit_event_head_covers",
              "5666bdd0f1fef06f15485fc4ea8d3fd2e9c42ce02692171af45f6cd279d493c4"),
          function(
              "audit_chain_guard",
              "9f07bf02a8cf2cc066140d45a30112e2ccfc12f35d63a317eb995ca71f56eb34"),
          function(
              "audit_checkpoint_immutable",
              "d8e29fc6a677072f5b10a00411b967f70e812bc56fe2547f748197fb2e490662"),
          function(
              "audit_anchor_halt_immutable",
              "be7c598ab20e83e5a7ef081b63fcea308cdf0d4e3078fab470c97d0cb86ad711"),
          function(
              "outbox_event_has_trail",
              "43ebc57265dff0ba61c0dd259fcfdc6dfb262c402c0e8f5482a87288f33c6835"),
          function(
              "control_run_database_time",
              "94f25c4c8912b8313014121c09e52119ede1dd23372dc37fb521cc59559e0cfd"),
          function(
              "control_run_no_removal",
              "ac5fccaac68c9b686148c912e885f2e8155813a4692b577c68f23adfcd884a3e"),
          // Chamada pelas funções dos gatilhos
          called(
              "status_transition_allowed(text, text, text)",
              "48c1a69ad76acee804c4a69179ed96c6e2fee869836a6d9b4856e10ac395a3a2"));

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
  private static Function function(String name, String bodySha256) {
    return called(name + "()", bodySha256);
  }

  /** Todas são {@code SECURITY INVOKER} do dono das tabelas, com o {@code search_path} fixo. */
  private static Function called(String signature, String bodySha256) {
    return new Function(
        signature, bodySha256, false, List.of("search_path=pg_catalog, pg_temp"), "app_migrator");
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
