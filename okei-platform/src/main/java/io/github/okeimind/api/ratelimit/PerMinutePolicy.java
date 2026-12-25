package io.github.okeimind.api.ratelimit;

/**
 * {@code perMinute} fichas por minuto num balde do mesmo tamanho: a janela completa é de um minuto.
 * Não tem o piso da política da credencial, porque nenhuma conta depende dela.
 */
record PerMinutePolicy(long perMinute) implements BucketPolicy {

  PerMinutePolicy {
    if (perMinute < 1) {
      throw new IllegalArgumentException("rate limit per minute must be at least 1");
    }
  }

  /** Esta política multiplicada por {@code factor}, no ritmo e no tamanho. */
  PerMinutePolicy times(int factor) {
    return new PerMinutePolicy(Math.multiplyExact(perMinute, factor));
  }

  @Override
  public long burst() {
    return perMinute;
  }
}
