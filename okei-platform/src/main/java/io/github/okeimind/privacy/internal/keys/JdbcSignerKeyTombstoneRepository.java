package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.Tombstone;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link SignerKeyTombstoneRepository} sobre o banco principal. A tabela não tem tenant nem RLS:
 * guarda só o {@code key_ref} opaco, o instante e o motivo. O {@link JdbcTemplate} entra na
 * transação do principal aberta na thread, a do passo 2 da destruição.
 */
public final class JdbcSignerKeyTombstoneRepository implements SignerKeyTombstoneRepository {

  private final JdbcTemplate jdbc;

  public JdbcSignerKeyTombstoneRepository(DataSource main) {
    this.jdbc = new JdbcTemplate(main);
  }

  @Override
  public boolean insertIfAbsent(Tombstone tombstone) {
    return jdbc.update(
            "INSERT INTO public.signer_key_tombstone (key_ref, destroyed_at, reason)"
                + " VALUES (?, ?, ?) ON CONFLICT (key_ref) DO NOTHING",
            tombstone.keyRef(),
            Timestamp.from(tombstone.destroyedAt()),
            tombstone.reason().value())
        == 1;
  }

  @Override
  public Map<UUID, Tombstone> all() {
    Map<UUID, Tombstone> tombstones = new LinkedHashMap<>();
    jdbc.query(
        "SELECT key_ref, destroyed_at, reason FROM public.signer_key_tombstone ORDER BY key_ref",
        row -> {
          Tombstone tombstone =
              new Tombstone(
                  row.getObject(1, UUID.class),
                  row.getTimestamp(2).toInstant(),
                  DestructionReason.fromValue(row.getString(3)));
          tombstones.put(tombstone.keyRef(), tombstone);
        });
    return tombstones;
  }
}
