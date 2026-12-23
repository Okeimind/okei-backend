package io.github.okeimind.audit.internal;

import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.DestructionVerifier.Alert;
import io.github.okeimind.privacy.Tombstone;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Item 3 do verificador de destruição: toda lápide do principal tem exatamente um evento {@code
 * signer.key_destroyed} com o mesmo {@code key_ref}, e todo evento desse tipo tem a lápide. Os
 * achados entram em {@code key_destruction_incomplete}.
 *
 * <p>Os eventos de todos os tenants vêm da função de bootstrap {@code list_destroyed_key_events},
 * pelo papel {@code app_worker}, sem {@code BYPASSRLS}: só {@code key_ref} e a quantidade, em ordem
 * de {@code key_ref}, em páginas por {@code p_after}. O item percorre essa lista e as lápides na
 * mesma ordem e acha, numa passada, lápide sem evento, evento sem lápide e mais de um evento por
 * {@code key_ref}.
 *
 * <p>A ordem é a do {@code uuid} do PostgreSQL: os 16 bytes sem sinal, da esquerda para a direita.
 * O {@link UUID#compareTo} do Java compara com sinal e daria outra ordem.
 */
public final class DestroyedKeyEventCheck implements DestructionVerifier.Check {

  /** Maior página aceita pela função. */
  public static final int MAX_PAGE = 10_000;

  /** A ordem do {@code uuid} no PostgreSQL. */
  static final Comparator<UUID> DATABASE_ORDER =
      (a, b) -> {
        int high = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return high != 0
            ? high
            : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
      };

  private static final String PAGE =
      "SELECT key_ref, event_count FROM public.list_destroyed_key_events(?, ?)";

  /** Quantidade de eventos de um {@code key_ref}. */
  public record EventCount(UUID keyRef, long count) {}

  /** Uma página da lista, em ordem de {@code key_ref}, depois de {@code after} (nulo = início). */
  @FunctionalInterface
  public interface EventCounts {
    List<EventCount> page(@Nullable UUID after, int limit);
  }

  private final EventCounts source;
  private final int pageSize;

  public DestroyedKeyEventCheck(DataSource dataSource) {
    this(dataSource, MAX_PAGE);
  }

  public DestroyedKeyEventCheck(DataSource dataSource, int pageSize) {
    this(database(dataSource), pageSize);
  }

  /** Item 3 sobre outra fonte da lista, com o mesmo contrato da função. */
  public DestroyedKeyEventCheck(EventCounts source, int pageSize) {
    if (pageSize < 1 || pageSize > MAX_PAGE) {
      throw new IllegalArgumentException("page size must be between 1 and " + MAX_PAGE);
    }
    this.source = source;
    this.pageSize = pageSize;
  }

  /** A lista pela função {@code list_destroyed_key_events}, no papel do {@code DataSource}. */
  public static EventCounts database(DataSource dataSource) {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    return (after, limit) ->
        jdbc.query(
            PAGE,
            (row, index) -> new EventCount(row.getObject(1, UUID.class), row.getLong(2)),
            after,
            limit);
  }

  @Override
  public Map<Alert, Set<UUID>> findings(Map<UUID, Tombstone> mainTombstones) {
    List<UUID> tombstones = new ArrayList<>(mainTombstones.keySet());
    tombstones.sort(DATABASE_ORDER);
    Set<UUID> incomplete = new TreeSet<>();
    int next = 0;
    UUID after = null;
    while (true) {
      List<EventCount> page = source.page(after, pageSize);
      for (EventCount events : page) {
        while (next < tombstones.size()
            && DATABASE_ORDER.compare(tombstones.get(next), events.keyRef()) < 0) {
          incomplete.add(tombstones.get(next++));
        }
        if (next < tombstones.size() && tombstones.get(next).equals(events.keyRef())) {
          next++;
          if (events.count() != 1) {
            incomplete.add(events.keyRef());
          }
        } else {
          incomplete.add(events.keyRef());
        }
      }
      if (page.size() < pageSize) {
        break;
      }
      after = page.getLast().keyRef();
    }
    while (next < tombstones.size()) {
      incomplete.add(tombstones.get(next++));
    }
    return Map.of(Alert.KEY_DESTRUCTION_INCOMPLETE, incomplete);
  }

  /**
   * Repetir a destruição não corrige este item: com a lápide já gravada o gancho não é chamado, e o
   * evento sem lápide ganharia outro evento. Os achados vão para investigação.
   */
  @Override
  public boolean correctable() {
    return false;
  }

  @Override
  public String toString() {
    return "DestroyedKeyEventCheck";
  }
}
