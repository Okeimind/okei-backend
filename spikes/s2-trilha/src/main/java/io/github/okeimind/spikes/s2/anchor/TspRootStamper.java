package io.github.okeimind.spikes.s2.anchor;

import eu.europa.esig.dss.enumerations.DigestAlgorithm;
import eu.europa.esig.dss.service.tsp.OnlineTSPSource;
import eu.europa.esig.dss.spi.DSSUtils;
import java.util.Objects;

/** Carimbo pelo {@code OnlineTSPSource} do DSS, o mesmo cliente do selo. */
public final class TspRootStamper implements RootStamper {

  private final OnlineTSPSource source;

  public TspRootStamper(String tsaUrl) {
    this.source = new OnlineTSPSource(Objects.requireNonNull(tsaUrl, "tsaUrl"));
  }

  @Override
  public byte[] stamp(byte[] data) {
    byte[] imprint = DSSUtils.digest(DigestAlgorithm.SHA256, data);
    return source.getTimeStampResponse(DigestAlgorithm.SHA256, imprint).getBytes();
  }
}
