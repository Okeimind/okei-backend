package io.github.okeimind.ops.internal.guard;

import io.github.okeimind.ops.internal.guard.MainTriggers.Function;
import io.github.okeimind.ops.internal.guard.MainTriggers.Trigger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Os gatilhos do banco principal, as funções deles e as que elas chamam, escritos à mão a partir
 * das migrações, sem ler a lista do código: é contra esta que ela é conferida. A migração que cria,
 * muda ou tira um gatilho muda as duas no mesmo commit.
 */
public final class MainTriggerExpectations {

  /** {@code tabela | gatilho | disparo | função | estado}. */
  private static final String TRIGGERS =
      """
      envelope | envelope_guard | BEFORE ROW INSERT UPDATE | public.envelope_guard() | O
      document | document_guard | BEFORE ROW INSERT UPDATE | public.document_guard() | O
      document | document_insert_guard | BEFORE ROW INSERT | public.envelope_content_insert_guard() | O
      signer | signer_guard | BEFORE ROW INSERT UPDATE | public.signer_guard() | O
      signer | signer_insert_guard | BEFORE ROW INSERT | public.envelope_content_insert_guard() | O
      signing_link | signing_link_guard | BEFORE ROW INSERT UPDATE | public.signing_link_guard() | O
      signature_field | signature_field_insert_guard | BEFORE ROW INSERT | public.signature_field_insert_guard() | O
      file | file_guard | BEFORE ROW UPDATE | public.file_guard() | O
      audit_event | audit_event_immutable | BEFORE ROW DELETE UPDATE | public.audit_event_immutable() | O
      audit_event | audit_event_immutable_truncate | BEFORE STATEMENT TRUNCATE | public.audit_event_immutable() | O
      audit_event | audit_event_chains | BEFORE ROW INSERT | public.audit_event_chains() | O
      audit_event | audit_event_head_covers | CONSTRAINT AFTER ROW INSERT DEFERRABLE INITIALLY DEFERRED | public.audit_event_head_covers() | O
      audit_chain | audit_chain_guard | BEFORE ROW INSERT DELETE UPDATE | public.audit_chain_guard() | O
      audit_chain | audit_chain_guard_truncate | BEFORE STATEMENT TRUNCATE | public.audit_chain_guard() | O
      audit_checkpoint | audit_checkpoint_immutable | BEFORE ROW DELETE UPDATE | public.audit_checkpoint_immutable() | O
      audit_checkpoint | audit_checkpoint_immutable_truncate | BEFORE STATEMENT TRUNCATE | public.audit_checkpoint_immutable() | O
      audit_checkpoint_leaf | audit_checkpoint_leaf_immutable | BEFORE ROW DELETE UPDATE | public.audit_checkpoint_immutable() | O
      audit_checkpoint_leaf | audit_checkpoint_leaf_immutable_truncate | BEFORE STATEMENT TRUNCATE | public.audit_checkpoint_immutable() | O
      audit_anchor_halt | audit_anchor_halt_immutable | BEFORE ROW DELETE UPDATE | public.audit_anchor_halt_immutable() | O
      audit_anchor_halt | audit_anchor_halt_immutable_truncate | BEFORE STATEMENT TRUNCATE | public.audit_anchor_halt_immutable() | O
      audit_anchor_halt_ack | audit_anchor_halt_ack_immutable | BEFORE ROW DELETE UPDATE | public.audit_anchor_halt_immutable() | O
      audit_anchor_halt_ack | audit_anchor_halt_ack_immutable_truncate | BEFORE STATEMENT TRUNCATE | public.audit_anchor_halt_immutable() | O
      outbox_event | outbox_event_has_trail | AFTER ROW INSERT | public.outbox_event_has_trail() | O
      control_run | control_run_database_time | BEFORE ROW INSERT UPDATE | public.control_run_database_time() | O
      control_run | control_run_no_removal | BEFORE STATEMENT DELETE TRUNCATE | public.control_run_no_removal() | O
      """;

  /** As funções da lista que nenhum gatilho executa direto, e quem as chama. */
  static final Map<String, Set<String>> CALLERS =
      Map.of(
          "status_transition_allowed",
          Set.of("envelope_guard", "document_guard", "signer_guard", "signing_link_guard"));

  /**
   * {@code função | SHA-256 do corpo | SECURITY | ajuste | dono}. O SHA-256 é o do {@code prosrc},
   * em UTF-8.
   */
  private static final String FUNCTIONS =
      """
      envelope_guard() | 62e40add753e952d21baa83d566d8559ad2349500381fa0698d28811497bf987 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      document_guard() | 6f13a1486820c558f5acd915cd1348f6e4e3895616cff3d894594b11898f6397 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      signer_guard() | aa03c45f81ce61ea07da825f8709649b7530102bc383ba4b434dfcbc89c17e51 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      signing_link_guard() | 01271e89d1c8836fa4763c69ea8f16d93c9d54622538ed57f2c68d0b14299d88 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      envelope_content_insert_guard() | d7bfe5c2a5442f288cea93893c6e4ddf71e3d0dbcdfeecef8ade4e9bae6888fe | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      signature_field_insert_guard() | ace461adc9dcf292320df3a726000467e5080b860f2c309af9b5f15b143b9105 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      file_guard() | aa583fe22231327136778d3d6d36c9d8b0c5073428e2681e32437774dec76ab9 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_event_immutable() | 7a7c4f1afcfff4d6a83b76f252b021d3bb4fdabf885c0b78b70ae3d4cc3df237 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_event_chains() | 5936c9afdeda3a75d172885584336e48262a3a6ce39d6c6d7feaf64a06bf86e1 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_event_head_covers() | 5666bdd0f1fef06f15485fc4ea8d3fd2e9c42ce02692171af45f6cd279d493c4 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_chain_guard() | 9f07bf02a8cf2cc066140d45a30112e2ccfc12f35d63a317eb995ca71f56eb34 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_checkpoint_immutable() | d8e29fc6a677072f5b10a00411b967f70e812bc56fe2547f748197fb2e490662 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_anchor_halt_immutable() | be7c598ab20e83e5a7ef081b63fcea308cdf0d4e3078fab470c97d0cb86ad711 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      outbox_event_has_trail() | 43ebc57265dff0ba61c0dd259fcfdc6dfb262c402c0e8f5482a87288f33c6835 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      control_run_database_time() | 94f25c4c8912b8313014121c09e52119ede1dd23372dc37fb521cc59559e0cfd | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      control_run_no_removal() | ac5fccaac68c9b686148c912e885f2e8155813a4692b577c68f23adfcd884a3e | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      status_transition_allowed(text, text, text) | 48c1a69ad76acee804c4a69179ed96c6e2fee869836a6d9b4856e10ac395a3a2 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      """;

  /** As tabelas da lista, em ordem alfabética: os rótulos de tabela dos gatilhos. */
  static final List<String> TABLES =
      List.of(
          "audit_anchor_halt",
          "audit_anchor_halt_ack",
          "audit_chain",
          "audit_checkpoint",
          "audit_checkpoint_leaf",
          "audit_event",
          "control_run",
          "document",
          "envelope",
          "file",
          "outbox_event",
          "signature_field",
          "signer",
          "signing_link");

  private MainTriggerExpectations() {}

  static List<Trigger> triggers() {
    return TRIGGERS
        .lines()
        .map(line -> line.split(" \\| "))
        .map(cells -> new Trigger(cells[0], cells[1], cells[2], cells[3], cells[4]))
        .toList();
  }

  static List<Function> functions() {
    return FUNCTIONS
        .lines()
        .map(line -> line.split(" \\| "))
        .map(cells ->
            new Function(
                cells[0], cells[1], cells[2].equals("DEFINER"), List.of(cells[3]), cells[4]))
        .toList();
  }

  /** Os gatilhos como {@code gatilho on tabela}, para o teste que lê o catálogo inteiro. */
  public static Set<String> names() {
    return triggers().stream()
        .map(trigger -> trigger.name() + " on " + trigger.table())
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /** Os nomes das funções da lista, sem os argumentos. */
  public static Set<String> functionNames() {
    return functions().stream().map(Function::name).collect(Collectors.toCollection(TreeSet::new));
  }

  /** Os nomes das funções que os gatilhos da lista executam. */
  public static Set<String> triggerFunctionNames() {
    return triggers().stream()
        .map(trigger -> trigger.function().replace("public.", "").replace("()", ""))
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /**
   * As funções de {@code bodies} citadas no corpo da função dada, fora ela mesma. O banco não
   * guarda a chamada feita num corpo em texto: a busca é pelo nome, sem distinguir maiúsculas, e
   * acusa também o nome que só aparece num comentário.
   */
  public static Set<String> called(Map<String, String> bodies, String function) {
    String body = bodies.getOrDefault(function, "");
    return bodies.keySet().stream()
        .filter(name -> !name.equals(function))
        .filter(name ->
            Pattern.compile("\\b" + Pattern.quote(name) + "\\b", Pattern.CASE_INSENSITIVE)
                .matcher(body)
                .find())
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /**
   * O que reprova entre as chamadas dos corpos e a lista: a função alcançada pelas dos gatilhos, em
   * qualquer salto, que não está na lista, com quem a chama, e a da lista que nenhuma alcança.
   *
   * @param bodies nome e corpo de toda função de {@code public}
   * @param triggerFunctions as funções que os gatilhos executam
   * @param listed os nomes na lista
   */
  public static List<String> callProblems(
      Map<String, String> bodies, Set<String> triggerFunctions, Set<String> listed) {
    List<String> problems = new ArrayList<>();
    Set<String> reached = new TreeSet<>();
    Deque<String> pending = new ArrayDeque<>(new TreeSet<>(triggerFunctions));
    while (!pending.isEmpty()) {
      String function = pending.remove();
      if (reached.add(function)) {
        for (String name : called(bodies, function)) {
          if (!listed.contains(name)) {
            problems.add(function + " calls " + name + ", which is not in the list");
          }
          pending.add(name);
        }
      }
    }
    new TreeSet<>(listed)
        .stream()
            .filter(name -> !reached.contains(name) || !bodies.containsKey(name))
            .forEach(name -> problems.add("unused in the list: " + name));
    return problems;
  }

  /** A definição lida e a esperada, por nome, para a falha do teste dizer o que mudou. */
  static Map<String, Trigger> byName(Iterable<Trigger> triggers) {
    Map<String, Trigger> byName = new TreeMap<>();
    triggers.forEach(trigger -> byName.put(trigger.name() + " on " + trigger.table(), trigger));
    return byName;
  }
}
