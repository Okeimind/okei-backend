package io.github.okeimind.sealing.signer;

/** Handshakes recusados desde que a JVM subiu, por ambiente e motivo. */
public interface RefusedHandshakesMXBean {
  long getCount();
}
