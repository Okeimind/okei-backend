package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.signer.adapters.kms.LocalPfxKeyAdapter;
import io.github.okeimind.sealing.signer.adapters.log.LocalSignatureLogAdapter;

/**
 * Escolha dos adaptadores das duas portas. O único valor que existe hoje é {@code local}, que só
 * vale no modo local; por isso, fora dele, o processo ainda não sobe.
 */
final class SignerAdapters {

  static final String KMS_ADAPTER = "okei.signer.kms.adapter";
  static final String LOG_ADAPTER = "okei.signer.log.adapter";

  private SignerAdapters() {}

  static PfxKeyPort keys(SignerProperties properties, Deployment deployment) {
    requireLocal(properties, deployment, KMS_ADAPTER);
    try {
      return LocalPfxKeyAdapter.fromFile(
          properties.requiredPath(LocalPfxKeyAdapter.MASTER_KEY_PROPERTY));
    } catch (IllegalStateException e) {
      // O adaptador só usa mensagens fixas.
      throw new StartupRefusedException(e.getMessage());
    }
  }

  static SignatureLogPort log(SignerProperties properties, Deployment deployment) {
    requireLocal(properties, deployment, LOG_ADAPTER);
    return new LocalSignatureLogAdapter(
        properties.requiredPath(LocalSignatureLogAdapter.DIRECTORY_PROPERTY));
  }

  private static void requireLocal(
      SignerProperties properties, Deployment deployment, String property) {
    boolean local = properties.required(property).equals("local");
    if (!local || deployment != Deployment.LOCAL) {
      throw new StartupRefusedException(
          property + " does not name an adapter that this environment accepts");
    }
  }

  /** Recusa um adaptador local fora do modo local, venha de onde vier. */
  static void requireAllowed(Deployment deployment, PfxKeyPort keys, SignatureLogPort log) {
    if (deployment == Deployment.LOCAL) {
      return;
    }
    if (keys instanceof LocalOnly) {
      throw new StartupRefusedException("the KMS adapter is local, outside the local mode");
    }
    if (log instanceof LocalOnly) {
      throw new StartupRefusedException("the log adapter is local, outside the local mode");
    }
  }
}
