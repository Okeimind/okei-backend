package io.github.okeimind.spikes.s2.anchor;

import eu.europa.esig.dss.enumerations.TimestampType;
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken;
import java.time.Instant;

/** Leitura do {@code TimeStampToken} gravado no checkpoint. */
public final class TimestampTokens {

  private TimestampTokens() {}

  public static TimestampToken parse(byte[] token) {
    try {
      return new TimestampToken(token, TimestampType.CONTENT_TIMESTAMP);
    } catch (Exception e) {
      throw new IllegalArgumentException("unreadable time-stamp token", e);
    }
  }

  /** {@code genTime} do carimbo. */
  public static Instant generationTime(byte[] token) {
    return parse(token).getGenerationTime().toInstant();
  }
}
