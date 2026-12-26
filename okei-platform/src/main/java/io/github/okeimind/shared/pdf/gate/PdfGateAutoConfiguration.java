package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.LocalEnvironmentGuard;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Liga a porta do PDF nos papéis que abrem o arquivo: {@code api}, {@code seal} e {@code
 * validator}. O {@code worker} não tem a porta: ele só transporta os bytes.
 */
@AutoConfiguration
@Profile({"api", "seal", "validator"})
public class PdfGateAutoConfiguration {

  private static final List<String> ROLES = List.of("api", "seal", "validator");

  /** Propriedade ausente ou fora da faixa, ou heap menor que a soma, recusa a subida aqui. */
  @Bean
  PdfGate pdfGate(Environment environment, ObjectProvider<MeterRegistry> registry) {
    String role =
        ROLES.stream()
            .filter(name -> environment.acceptsProfiles(Profiles.of(name)))
            .findFirst()
            .orElseThrow();
    PdfGateSettings settings =
        PdfGateSettings.from(environment, role, LocalEnvironmentGuard.isLocalMode(environment))
            .requireHeap(Runtime.getRuntime().maxMemory());
    return new PdfGate(
        settings,
        new PdfGateMetrics(registry.getIfAvailable(SimpleMeterRegistry::new), settings.cleanup()));
  }
}
