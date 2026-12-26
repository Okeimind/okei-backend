package io.github.okeimind.api;

import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.privacy.KeystoreTestSupport;
import io.github.okeimind.shared.pdf.gate.TestPdfGate;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

/**
 * Sobe o teste no papel {@code api}, o único que registra a {@code /v1}. Todo teste que chama a
 * {@code /v1} leva esta anotação. Fora do modo local, o papel exige o keystore, uma {@code KmsPort}
 * e as duas chaves de HMAC da API; o {@link Initializer} entrega um keystore que nunca é aberto
 * ({@link KeystoreTestSupport#UNUSED_KEYSTORE}), um {@code InMemoryKms} e as chaves do cursor e do
 * balde geradas nesta subida, com a menor precedência: a propriedade que o teste declara vale
 * antes.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@ActiveProfiles("api")
@ContextConfiguration(initializers = ApiRole.Initializer.class)
public @interface ApiRole {

  /** Keystore sem uso, KMS em memória, as chaves de HMAC da API e a porta do PDF. */
  final class Initializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @Override
    public void initialize(ConfigurableApplicationContext context) {
      Map<String, Object> properties = new LinkedHashMap<>();
      for (String property : KeystoreTestSupport.UNUSED_KEYSTORE) {
        int equals = property.indexOf('=');
        properties.put(property.substring(0, equals), property.substring(equals + 1));
      }
      properties.put(HmacKeys.CURSOR_KEY, TestCursorKeys.generated());
      properties.put(HmacKeys.BUCKET_KEY, TestCursorKeys.generated());
      TestPdfGate.register(properties::put);
      context
          .getEnvironment()
          .getPropertySources()
          .addLast(new MapPropertySource("apiRoleTest", properties));
      KeystoreTestSupport.inMemoryKms().initialize(context);
    }
  }
}
