package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * Trilha e âncora em memória para os testes de unidade, com as mesmas chaves de paginação da fonte
 * do banco. Conta as consultas por método e guarda o maior número de linhas devolvido numa só
 * consulta. Os testes mexem nas linhas à vontade, como o administrador do banco.
 */
public final class InMemoryTrail implements TrailSource {

  private static final Comparator<Leaf> SCOPE_LEAF_ORDER =
      Comparator.comparingLong(Leaf::seq).thenComparingLong(Leaf::checkpointId);
  private static final Comparator<Leaf> CHECKPOINT_LEAF_ORDER =
      Comparator.comparingInt(Leaf::index).thenComparing(leaf -> leaf.scope().opaque());

  /** Eventos por ambiente e escopo, em ordem de {@code seq}. */
  public final Map<String, Map<AuditScope, TreeMap<Long, Event>>> events = new HashMap<>();

  public final Map<String, Map<AuditScope, Head>> heads = new HashMap<>();
  public final Map<String, TreeMap<Long, Checkpoint>> checkpoints = new HashMap<>();
  public final Map<String, List<Leaf>> leaves = new HashMap<>();

  public final Map<String, AtomicInteger> calls = new HashMap<>();
  public int largestPage;

  public TreeMap<Long, Event> events(String environment, AuditScope scope) {
    return events
        .computeIfAbsent(environment, e -> new HashMap<>())
        .computeIfAbsent(scope, s -> new TreeMap<>());
  }

  public Map<AuditScope, Head> heads(String environment) {
    return heads.computeIfAbsent(environment, e -> new HashMap<>());
  }

  public TreeMap<Long, Checkpoint> checkpoints(String environment) {
    return checkpoints.computeIfAbsent(environment, e -> new TreeMap<>());
  }

  public List<Leaf> leaves(String environment) {
    return leaves.computeIfAbsent(environment, e -> new ArrayList<>());
  }

  public int calls(String method) {
    return calls.getOrDefault(method, new AtomicInteger()).get();
  }

  private <T> List<T> page(String method, List<T> rows, int limit) {
    calls.computeIfAbsent(method, m -> new AtomicInteger()).incrementAndGet();
    List<T> page = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
    largestPage = Math.max(largestPage, page.size());
    return page;
  }

  private static List<AuditScope> after(
      java.util.Collection<AuditScope> scopes, @Nullable AuditScope after) {
    TreeSet<AuditScope> sorted = new TreeSet<>(ScopeSelection.ORDER);
    sorted.addAll(scopes);
    return new ArrayList<>(after == null ? sorted : sorted.tailSet(after, false));
  }

  @Override
  public List<AuditScope> headScopes(String environment, @Nullable AuditScope after, int limit) {
    return page("headScopes", after(heads(environment).keySet(), after), limit);
  }

  @Override
  public List<AuditScope> eventScopes(String environment, @Nullable AuditScope after, int limit) {
    List<AuditScope> withEvents =
        events.getOrDefault(environment, Map.of()).entrySet().stream()
            .filter(entry -> !entry.getValue().isEmpty())
            .map(Map.Entry::getKey)
            .toList();
    return page("eventScopes", after(withEvents, after), limit);
  }

  @Override
  public List<AuditScope> leafScopes(String environment, @Nullable AuditScope after, int limit) {
    return page(
        "leafScopes", after(leaves(environment).stream().map(Leaf::scope).toList(), after), limit);
  }

  @Override
  public Optional<Head> head(String environment, AuditScope scope) {
    calls.computeIfAbsent("head", m -> new AtomicInteger()).incrementAndGet();
    return Optional.ofNullable(heads(environment).get(scope));
  }

  @Override
  public List<Event> events(String environment, AuditScope scope, long afterSeq, int limit) {
    return page(
        "events",
        new ArrayList<>(events(environment, scope).tailMap(afterSeq, false).values()),
        limit);
  }

  @Override
  public @Nullable String eventHash(String environment, AuditScope scope, long seq) {
    calls.computeIfAbsent("eventHash", m -> new AtomicInteger()).incrementAndGet();
    Event event = events(environment, scope).get(seq);
    return event == null ? null : event.hash();
  }

  @Override
  public List<Checkpoint> checkpoints(String environment, long afterId, int limit) {
    return page(
        "checkpoints",
        new ArrayList<>(checkpoints(environment).tailMap(afterId, false).values()),
        limit);
  }

  @Override
  public List<Leaf> checkpointLeaves(
      String environment, long checkpointId, @Nullable Leaf after, int limit) {
    List<Leaf> rows =
        leaves(environment).stream()
            .filter(leaf -> leaf.checkpointId() == checkpointId)
            .sorted(CHECKPOINT_LEAF_ORDER)
            .filter(leaf -> after == null || CHECKPOINT_LEAF_ORDER.compare(leaf, after) > 0)
            .toList();
    return page("checkpointLeaves", rows, limit);
  }

  @Override
  public List<Leaf> scopeLeaves(
      String environment, AuditScope scope, @Nullable Leaf after, int limit) {
    List<Leaf> rows =
        leaves(environment).stream()
            .filter(leaf -> leaf.scope().equals(scope))
            .sorted(SCOPE_LEAF_ORDER)
            .filter(leaf -> after == null || SCOPE_LEAF_ORDER.compare(leaf, after) > 0)
            .toList();
    return page("scopeLeaves", rows, limit);
  }
}
