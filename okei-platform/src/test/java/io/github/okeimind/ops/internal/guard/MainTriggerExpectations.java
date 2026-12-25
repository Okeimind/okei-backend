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
      api_credential | api_credential_revocation_guard | BEFORE ROW UPDATE | public.api_credential_revocation_guard() | O
      notification | notification_insert_guard | BEFORE ROW INSERT | public.notification_insert_guard() | O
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
   * {@code função | SHA-256 da definição | SECURITY | ajuste | dono}. O SHA-256 é o da saída de
   * {@code pg_get_functiondef}, em UTF-8.
   */
  private static final String FUNCTIONS =
      """
      envelope_guard() | 2cb24b0834d7ed8ef81114b1c53871f85a2e44de8597f6e7c287b1e4e45e3391 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      document_guard() | f48f64f69a2b1340955bb0b20c9470eb1f937eb392400ce3090367283f5465da | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      signer_guard() | c3937572bc52473b21d794a2be08de108faf53a93e184e3b935e276221f2097b | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      signing_link_guard() | 81e948332273fba0db9d622823d277f9554737f9e35c5cc5577828111583d321 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      envelope_content_insert_guard() | 77adcf6088e27689665bc2cdffc8499ed3f699e2ca6745e06e760547e7493a95 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      signature_field_insert_guard() | c4e762c4b8d9c5a1339e5f9579a0a83827c509293ced266179d4424101f2b4cd | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      file_guard() | 482c06705f1134a10fc9fa46cdd28e9c26a0d8a2a40641d49313ce4643e690db | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_event_immutable() | 8953684da00b8a5be401fb5329e715052aac176374849a14733ca8132c5f4daa | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_event_chains() | 6076f8dcd9262787c8f4954d2066b925d43a01eeb199fed787058348e9ff8e9e | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_event_head_covers() | 73e5f05425cd3204ae0ac0e9a8dd87bfa7e677279335f76d9505284749844fab | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_chain_guard() | d1182db0180c7b2ca279c017e673d182f70f230bb59511f068940b5c50a7c90b | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_checkpoint_immutable() | 18e475cd82711aa480724270efdf9e641cc6b3d87406127905bdc31f238d2e95 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      audit_anchor_halt_immutable() | d99b6405a7cbe78fcd428cee7c7244508d622f11fc3c6c42c90940a9c11b285e | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      outbox_event_has_trail() | ed47e4bcb33b3a901fd481574cfdaa9505b5fa2abe469c83b0d4a3428c77063e | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      control_run_database_time() | b0fcd1d62fe36bb53340a25afbb964420d6b194dc919d14611b21ad379bbc78c | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      control_run_no_removal() | 9b17b9421f49e6a9bb1b178b3b35b3e6c81b4f1087b385307e3c625b6e2249ae | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      notification_insert_guard() | 97e67051d79fb34dc690dd9f3e956456e1cf9cb4f625a171a98793eb7002ca55 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      api_credential_revocation_guard() | 75adea2548a6b997bb54ea9bd7a6b3c5e3ed4a231bf7f7cfd67d36b6148399d5 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      status_transition_allowed(text, text, text) | 632b1d12fda410b3e9ae02573bf613a2ff8040dcf16a2cfad4d272e565779736 | INVOKER | search_path=pg_catalog, pg_temp | app_migrator
      """;

  /** As tabelas da lista, em ordem alfabética: os rótulos de tabela dos gatilhos. */
  static final List<String> TABLES =
      List.of(
          "api_credential",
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
          "notification",
          "outbox_event",
          "signature_field",
          "signer",
          "signing_link");

  private MainTriggerExpectations() {}

  /** As linhas dos gatilhos como estão escritas aqui. */
  public static List<String> triggerLines() {
    return TRIGGERS.lines().toList();
  }

  /** As linhas das funções como estão escritas aqui. */
  public static List<String> functionLines() {
    return FUNCTIONS.lines().toList();
  }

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
