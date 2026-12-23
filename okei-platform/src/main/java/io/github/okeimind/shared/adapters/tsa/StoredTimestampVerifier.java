package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.InvalidTimestampException;
import io.github.okeimind.shared.InvalidTimestampException.Reason;
import io.github.okeimind.shared.StoredTimestampCheck;
import io.github.okeimind.shared.TimestampEnvironment;
import java.security.MessageDigest;
import java.security.cert.TrustAnchor;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.tsp.TimeStampToken;
import org.bouncycastle.tsp.TimeStampTokenInfo;

/**
 * {@link StoredTimestampCheck} sobre o verificador de resposta da porta ({@link
 * TimestampResponseVerifier#verifySigner}), com as âncoras de confiança de cada ambiente lidas da
 * mesma configuração da {@link TsaTimestampAdapter}. Sem rede e sem estado além das âncoras.
 *
 * <p>Ambiente sem âncora configurada recusa todo token com {@code untrusted_tsa}. O nonce, a
 * política e o desvio do {@code genTime} são do pedido e ficam fora: o token guardado não tem
 * pedido.
 */
public final class StoredTimestampVerifier implements StoredTimestampCheck {

  private final Map<TimestampEnvironment, Set<TrustAnchor>> trustAnchors;

  StoredTimestampVerifier(Map<TimestampEnvironment, Set<TrustAnchor>> trustAnchors) {
    Map<TimestampEnvironment, Set<TrustAnchor>> copy = new EnumMap<>(TimestampEnvironment.class);
    trustAnchors.forEach((environment, anchors) -> copy.put(environment, Set.copyOf(anchors)));
    this.trustAnchors = copy;
  }

  /** Conferência com as âncoras de cada ambiente configurado na porta. */
  public static StoredTimestampVerifier of(TsaTimestampAdapter port) {
    return new StoredTimestampVerifier(port.trustAnchors());
  }

  @Override
  public Optional<Reason> check(
      TimestampEnvironment environment, byte[] token, byte[] sha256Digest) {
    Objects.requireNonNull(environment, "environment");
    Set<TrustAnchor> anchors = trustAnchors.getOrDefault(environment, Set.of());
    TimeStampToken stamp;
    try {
      stamp = new TimeStampToken(new CMSSignedData(token));
    } catch (Exception e) {
      // O texto da exceção pode trazer bytes do token
      return Optional.of(Reason.NO_TOKEN);
    }
    if (anchors.isEmpty()) {
      return Optional.of(Reason.UNTRUSTED_TSA);
    }
    TimeStampTokenInfo info = stamp.getTimeStampInfo();
    Instant genTime = info.getGenTime().toInstant();
    try {
      TimestampResponseVerifier.verifySigner(environment, stamp, anchors, genTime);
    } catch (InvalidTimestampException e) {
      return Optional.of(e.kind());
    }
    if (!NISTObjectIdentifiers.id_sha256.equals(info.getMessageImprintAlgOID())
        || !MessageDigest.isEqual(sha256Digest, info.getMessageImprintDigest())) {
      return Optional.of(Reason.MESSAGE_IMPRINT_MISMATCH);
    }
    return Optional.empty();
  }

  @Override
  public String toString() {
    return "StoredTimestampVerifier[environments=" + trustAnchors.keySet() + "]";
  }
}
