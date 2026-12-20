package io.github.okeimind.audit.verify;

import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.env.Environment;

/**
 * Parâmetros do verificador, com o prefixo {@code okei.audit.verify} quando lidos da configuração.
 *
 * @param maxStampDelay distância máxima entre o {@code genTime} do carimbo e o {@code created_at}
 *     do checkpoint, para antes ou para depois; fora dela, {@code STAMP_TIME_MISMATCH}
 * @param gapLimit intervalo máximo entre os {@code genTime} de checkpoints consecutivos; acima
 *     dele, lacuna ({@code anchor_gap}), que é sinal e não reprova. Também é a antecedência que faz
 *     de um evento um evento retroativo
 * @param genTimeResolution resolução do {@code genTime} da TSA (a de teste trunca no segundo)
 * @param clockSkew diferença de relógio aceita entre o servidor e a TSA
 * @param pageSize linhas por consulta: eventos, folhas, checkpoints e escopos
 * @param timeLimit tempo máximo da verificação, medido pelo relógio injetado; esgotado, o relatório
 *     sai incompleto e não passa
 * @param queryTimeout tempo máximo de cada consulta ao banco
 * @param maxListedFindings teto de achados, escopos e sinais listados no relatório; o que passa do
 *     teto entra só nas contagens
 */
public record VerifierOptions(
    @DefaultValue("5m") Duration maxStampDelay,
    @DefaultValue("75m") Duration gapLimit,
    @DefaultValue("1s") Duration genTimeResolution,
    @DefaultValue("1s") Duration clockSkew,
    @DefaultValue("500") int pageSize,
    @DefaultValue("1h") Duration timeLimit,
    @DefaultValue("60s") Duration queryTimeout,
    @DefaultValue("1000") int maxListedFindings) {

  /** Prefixo das propriedades. */
  public static final String PREFIX = "okei.audit.verify";

  /** Maior página aceita. */
  public static final int MAX_PAGE_SIZE = 50_000;

  public VerifierOptions {
    positive(maxStampDelay, "maxStampDelay");
    positive(gapLimit, "gapLimit");
    Objects.requireNonNull(genTimeResolution, "genTimeResolution");
    Objects.requireNonNull(clockSkew, "clockSkew");
    if (genTimeResolution.isNegative() || clockSkew.isNegative()) {
      throw new IllegalArgumentException("genTimeResolution and clockSkew must not be negative");
    }
    if (maxStampDelay.compareTo(genTimeResolution.plus(clockSkew)) < 0) {
      // Uma tolerância menor que a resolução mais a diferença de relógio reprova cadeia íntegra
      throw new IllegalArgumentException(
          "maxStampDelay must cover genTimeResolution plus clockSkew");
    }
    if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
      throw new IllegalArgumentException("pageSize must be between 1 and " + MAX_PAGE_SIZE);
    }
    positive(timeLimit, "timeLimit");
    positive(queryTimeout, "queryTimeout");
    if (queryTimeout.toSeconds() < 1) {
      throw new IllegalArgumentException("queryTimeout must be at least one second");
    }
    if (maxListedFindings < 1) {
      throw new IllegalArgumentException("maxListedFindings must be positive");
    }
  }

  /** Valores padrão: 5 min, 1 h 15 min, 1 s, 1 s, 500 linhas, 1 h, 60 s e 1000 itens. */
  public static VerifierOptions defaults() {
    return new VerifierOptions(
        Duration.ofMinutes(5),
        Duration.ofMinutes(75),
        Duration.ofSeconds(1),
        Duration.ofSeconds(1),
        500,
        Duration.ofHours(1),
        Duration.ofSeconds(60),
        1000);
  }

  /** Lê as propriedades {@code okei.audit.verify.*}, com os padrões para as que faltam. */
  public static VerifierOptions from(Environment environment) {
    return Binder.get(environment).bindOrCreate(PREFIX, Bindable.of(VerifierOptions.class));
  }

  public VerifierOptions withMaxStampDelay(Duration delay) {
    return new VerifierOptions(
        delay,
        gapLimit,
        genTimeResolution,
        clockSkew,
        pageSize,
        timeLimit,
        queryTimeout,
        maxListedFindings);
  }

  public VerifierOptions withPageSize(int size) {
    return new VerifierOptions(
        maxStampDelay,
        gapLimit,
        genTimeResolution,
        clockSkew,
        size,
        timeLimit,
        queryTimeout,
        maxListedFindings);
  }

  public VerifierOptions withTimeLimit(Duration limit) {
    return new VerifierOptions(
        maxStampDelay,
        gapLimit,
        genTimeResolution,
        clockSkew,
        pageSize,
        limit,
        queryTimeout,
        maxListedFindings);
  }

  private static void positive(Duration value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isNegative() || value.isZero()) {
      throw new IllegalArgumentException(name + " must be positive");
    }
  }
}
