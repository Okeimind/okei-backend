package io.github.okeimind.api.internal.ratelimit;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.BucketConfiguration;
import io.github.bucket4j.TimeMeter;
import io.github.bucket4j.VerboseResult;
import io.github.bucket4j.distributed.ExpirationAfterWriteStrategy;
import io.github.bucket4j.distributed.jdbc.CustomColumnProvider;
import io.github.bucket4j.distributed.jdbc.PrimaryKeyMapper;
import io.github.bucket4j.distributed.proxy.AbstractProxyManager;
import io.github.bucket4j.distributed.proxy.ClientSideConfig;
import io.github.bucket4j.distributed.proxy.ProxyManager;
import io.github.bucket4j.distributed.remote.CommandResult;
import io.github.bucket4j.distributed.remote.MutableBucketEntry;
import io.github.bucket4j.distributed.remote.RemoteBucketState;
import io.github.bucket4j.distributed.remote.Request;
import io.github.bucket4j.postgresql.Bucket4jPostgreSQL;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;

/**
 * Estado dos baldes na tabela {@code public.rate_limit_bucket}, pelo gerenciador do Bucket4j que
 * trava a linha com {@code SELECT ... FOR UPDATE}. A tabela não tem tenant: a chave é o resumo HMAC
 * calculado por quem chama, e a linha guarda só o estado e o vencimento.
 *
 * <p>Cada consumo usa conexão e transação próprias, tiradas do pool do limitador ({@link
 * LimiterDataSource}), fora de qualquer transação do negócio e sem contexto de tenant. O tempo
 * máximo de cada comando no banco é o {@code lock_timeout} e o {@code statement_timeout} da sessão
 * desse pool; o {@code requestTimeout} do Bucket4j fica como teto de reserva, conferido entre os
 * comandos e passado ao {@code setQueryTimeout} do JDBC. O tempo do balde vem do {@link Clock}
 * injetado, nunca do relógio do banco nem do sistema.
 */
public final class BucketStateRepository {

  /** Tabela do estado dos baldes. */
  public static final String TABLE = "public.rate_limit_bucket";

  private static final ExpirationAfterWriteStrategy FULL_AGAIN =
      ExpirationAfterWriteStrategy.basedOnTimeForRefillingBucketUpToMax(Duration.ZERO);

  private final ProxyManager<byte[]> proxies;

  /** Sobre um gerenciador já montado; os testes trocam o gerenciador por um que falha. */
  public BucketStateRepository(ProxyManager<byte[]> proxies) {
    this.proxies = Objects.requireNonNull(proxies, "proxies");
  }

  /**
   * Sobre o PostgreSQL de {@code dataSource}, com o tempo de {@code clock} e o tempo máximo {@code
   * timeout} no consumo inteiro.
   */
  public static BucketStateRepository postgres(
      DataSource dataSource, Clock clock, Duration timeout) {
    PrimaryKeyMapper<byte[]> bytes = PreparedStatement::setBytes;
    ProxyManager<byte[]> proxies =
        Bucket4jPostgreSQL.selectForUpdateBasedBuilder(dataSource)
            .primaryKeyMapper(bytes)
            .table(TABLE)
            .idColumn("key_hmac")
            .stateColumn("state")
            .addCustomColumn(new ExpiresAt())
            .clientClock(new ClockTimeMeter(clock))
            .requestTimeout(timeout)
            .build();
    warmUp();
    return new BucketStateRepository(proxies);
  }

  /**
   * Roda uma vez, em memória, o mesmo comando de consumo que vai ao banco, para a carga das classes
   * do Bucket4j acontecer na subida e não somar ao tempo máximo da primeira consulta.
   */
  private static void warmUp() {
    BucketStateRepository memory = new BucketStateRepository(new InMemory());
    byte[] key = new byte[32];
    memory.tryConsume(key, 1, 2, 60);
    memory.tryConsume(key, 3, 2, 60);
  }

  /**
   * Consome até {@code requested} fichas do balde {@code key}, num comando só, para um grupo de
   * requisições da mesma chave. O balde é criado cheio com {@code capacity} fichas e reabastecido
   * aos poucos com {@code perMinute} fichas por minuto.
   */
  public StoreResult.Batch tryConsume(byte[] key, long requested, long capacity, long perMinute) {
    BucketConfiguration configuration =
        BucketConfiguration.builder()
            .addLimit(
                Bandwidth.builder()
                    .capacity(capacity)
                    .refillGreedy(perMinute, Duration.ofMinutes(1))
                    .build())
            .build();
    VerboseResult<Long> result =
        proxies
            .builder()
            .build(key, () -> configuration)
            .asVerbose()
            .tryConsumeAsMuchAsPossible(requested);
    long available = result.getDiagnostics().getAvailableTokens();
    long next =
        available > 0
            ? 0
            : result
                .getState()
                .calculateDelayNanosAfterWillBePossibleToConsume(
                    1, result.getOperationTimeNanos(), false);
    return new StoreResult.Batch(
        requested, result.getValue(), available, next, result.getOperationTimeNanos());
  }

  /** Gerenciador em memória do aquecimento: um estado só, com o tempo parado. */
  private static final class InMemory extends AbstractProxyManager<byte[]> {

    private byte @Nullable [] state;

    InMemory() {
      super(ClientSideConfig.getDefault());
    }

    @Override
    protected synchronized <T> CommandResult<T> execute(byte[] key, Request<T> request) {
      MutableBucketEntry entry = new MutableBucketEntry(state);
      CommandResult<T> result = request.getCommand().execute(entry, 0L);
      if (entry.isStateModified()) {
        state = entry.getStateBytes(request.getBackwardCompatibilityVersion());
      }
      return result;
    }

    @Override
    protected <T> CompletableFuture<CommandResult<T>> executeAsync(byte[] key, Request<T> request) {
      throw new UnsupportedOperationException();
    }

    @Override
    protected CompletableFuture<Void> removeAsync(byte[] key) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void removeProxy(byte[] key) {
      state = null;
    }

    @Override
    public boolean isAsyncModeSupported() {
      return false;
    }
  }

  /** Tempo do Bucket4j sobre o {@link Clock} injetado, em nanossegundos desde a época. */
  public static final class ClockTimeMeter implements TimeMeter {

    private final Clock clock;

    public ClockTimeMeter(Clock clock) {
      this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public long currentTimeNanos() {
      Instant now = clock.instant();
      return Math.addExact(Math.multiplyExact(now.getEpochSecond(), 1_000_000_000L), now.getNano());
    }

    @Override
    public boolean isWallClockBased() {
      return true;
    }
  }

  /**
   * {@code expires_at}: o instante, pelo tempo do balde, em que ele volta cheio. Depois dele a
   * linha equivale a um balde novo e pode ser apagada.
   */
  private static final class ExpiresAt implements CustomColumnProvider<byte[]> {

    @Override
    public void setCustomField(
        byte[] key,
        int paramIndex,
        PreparedStatement statement,
        RemoteBucketState state,
        long currentTimeNanos)
        throws SQLException {
      long ttlMillis = Math.max(0, FULL_AGAIN.calculateTimeToLiveMillis(state, currentTimeNanos));
      Instant expires = Instant.ofEpochSecond(0, currentTimeNanos).plusMillis(ttlMillis);
      statement.setObject(paramIndex, OffsetDateTime.ofInstant(expires, ZoneOffset.UTC));
    }

    @Override
    public String getCustomFieldName() {
      return "expires_at";
    }
  }
}
