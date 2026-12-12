package io.github.okeimind.privacy;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;

/**
 * Apoio dos testes que sobem a aplicação nos perfis {@code api}, {@code worker} ou {@code seal} sem
 * precisar do keystore: um endereço que nunca é aberto (o pool só conecta na primeira consulta) e
 * um {@link InMemoryKms}.
 */
public final class KeystoreTestSupport {

  /** Configuração do keystore que não é usada pelo teste. Nenhuma conexão é aberta. */
  public static final String[] UNUSED_KEYSTORE = {
    "okei.keystore.datasource.url=jdbc:postgresql://127.0.0.1:9/unused_keystore",
    "okei.keystore.datasource.username=unused",
    "okei.keystore.datasource.password=unused"
  };

  private KeystoreTestSupport() {}

  /** Registra um {@link InMemoryKms} como bean. */
  public static ApplicationContextInitializer<ConfigurableApplicationContext> inMemoryKms() {
    return context ->
        ((GenericApplicationContext) context).registerBean("inMemoryKms", InMemoryKms.class);
  }
}
