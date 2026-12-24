package io.github.okeimind;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.core.importer.Location;
import java.util.regex.Pattern;

/**
 * Tira das regras de produção as classes do {@code okei-seal-signer}, que entra só em escopo {@code
 * test}. O corte é pelo artefato, e não pelo pacote: uma classe do {@code okei-platform} posta no
 * pacote do assinante continua sob as regras.
 */
final class SealSignerArtifact implements ImportOption {

  private static final Pattern ARTIFACT =
      Pattern.compile(".*(?:/okei-seal-signer/target/classes/|/okei-seal-signer-[^/]*\\.jar!).*");

  @Override
  public boolean includes(Location location) {
    return !location.matches(ARTIFACT);
  }
}
