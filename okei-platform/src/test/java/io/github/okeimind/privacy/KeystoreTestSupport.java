package io.github.okeimind.privacy;

import io.github.okeimind.shared.RoleCatalogDriver;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;

/**
 * Apoio dos testes que sobem a aplicação nos perfis {@code api}, {@code worker} ou {@code seal} sem
 * precisar do keystore: um banco de mentira, que só responde à conferência do papel da subida
 * ({@link RoleCatalogDriver}), e um {@link InMemoryKms}.
 */
public final class KeystoreTestSupport {

  public static final String UNUSED_KEYSTORE_URL = RoleCatalogDriver.PREFIX + "unused_keystore";

  /** Configuração do keystore que não é usada pelo teste, com o papel e o administrador dele. */
  public static final String[] UNUSED_KEYSTORE = {
    "okei.keystore.datasource.url=" + UNUSED_KEYSTORE_URL,
    "okei.keystore.datasource.username=ks_app",
    "okei.keystore.datasource.password=unused",
    "okei.keystore.migration-role=okei_keystore_admin"
  };

  private KeystoreTestSupport() {}

  /** Registra um {@link InMemoryKms} como bean. */
  public static ApplicationContextInitializer<ConfigurableApplicationContext> inMemoryKms() {
    return context ->
        ((GenericApplicationContext) context).registerBean("inMemoryKms", InMemoryKms.class);
  }
}
