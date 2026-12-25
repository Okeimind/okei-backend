package io.github.okeimind.sealing.protocol;

import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * Pedido de assinatura de um digest. Tem estes seis campos e nenhum outro.
 *
 * <p>O {@code documentId} e o {@code jobId} são só dado para o registro da assinatura: quem os
 * envia pode estar comprometido, e o assinante não decide nada por eles.
 */
public record SignRequest(
    byte version,
    SealAlgorithm algorithm,
    SealEnvironment environment,
    UUID documentId,
    UUID jobId,
    byte[] digest) {

  /** Única versão aceita do protocolo. */
  public static final byte VERSION = 1;

  public SignRequest {
    if (version != VERSION) {
      throw new ProtocolException(ProtocolException.Reason.UNKNOWN_VERSION);
    }
    Objects.requireNonNull(algorithm, "algorithm");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(documentId, "documentId");
    Objects.requireNonNull(jobId, "jobId");
    if (digest.length != algorithm.digestLength()) {
      throw new ProtocolException(ProtocolException.Reason.WRONG_LENGTH);
    }
    digest = digest.clone();
  }

  /** Pedido na versão corrente do protocolo. */
  public static SignRequest of(
      SealAlgorithm algorithm,
      SealEnvironment environment,
      UUID documentId,
      UUID jobId,
      byte[] digest) {
    return new SignRequest(VERSION, algorithm, environment, documentId, jobId, digest);
  }

  /** Cópia do digest. */
  @Override
  public byte[] digest() {
    return digest.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof SignRequest that
        && version == that.version
        && algorithm == that.algorithm
        && environment == that.environment
        && documentId.equals(that.documentId)
        && jobId.equals(that.jobId)
        && Arrays.equals(digest, that.digest);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        version, algorithm, environment, documentId, jobId, Arrays.hashCode(digest));
  }

  /** Só o ambiente e os ids. */
  @Override
  public String toString() {
    return "SignRequest[environment="
        + environment.id()
        + ", documentId="
        + documentId
        + ", jobId="
        + jobId
        + "]";
  }
}
