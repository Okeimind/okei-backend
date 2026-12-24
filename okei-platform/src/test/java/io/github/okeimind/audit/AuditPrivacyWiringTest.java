package io.github.okeimind.audit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.audit.internal.AuditAutoConfiguration;
import io.github.okeimind.audit.internal.AuditPrivacyAutoConfiguration;
import io.github.okeimind.audit.internal.DestroyedKeyEventCheck;
import io.github.okeimind.audit.internal.JdbcAuditTrail;
import io.github.okeimind.audit.internal.KeyDestroyedEventHook;
import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.privacy.InMemoryKms;
import io.github.okeimind.privacy.InMemorySignerKeyRepository;
import io.github.okeimind.privacy.KeyDestruction;
import io.github.okeimind.privacy.KeyDestructionHook;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.internal.keys.DestructionAutoConfiguration;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;

/**
 * Ligação da trilha com a destruição de chave pelas configurações automáticas reais, sem banco e
 * sem o Compose: roda no CI. No perfil {@code worker}, o gancho da destruição é o do evento {@code
 * signer.key_destroyed}, o {@code KeyDestruction} o usa, o item 3 está entre as cobranças do
 * verificador e a trilha usa o catálogo padrão. Fora do perfil, nada disso existe.
 */
class AuditPrivacyWiringTest {

  @TempDir Path worm;

  private ApplicationContextRunner runner() {
    DataSource unused = new SimpleDriverDataSource();
    return new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                AuditAutoConfiguration.class,
                AuditPrivacyAutoConfiguration.class,
                DestructionAutoConfiguration.class))
        .withBean(DataSource.class, () -> unused)
        .withBean(Clock.class, Clock::systemUTC)
        .withBean(TenantContext.class, UnusedTenantContext::new)
        .withBean(
            KeyService.class,
            () ->
                new KeyService(
                    new InMemorySignerKeyRepository(), new InMemoryKms(), Clock.systemUTC()))
        .withBean(JdbcSignerKeyRepository.class, () -> new JdbcSignerKeyRepository(unused))
        .withBean(WormPort.class, () -> new LocalWormAdapter(worm));
  }

  @Test
  void workerWiresTheEventHookTheItemThreeAndTheStandardCatalog() {
    runner()
        .withPropertyValues("spring.profiles.active=worker")
        .run(context -> {
          assertThat(context).hasNotFailed();
          KeyDestructionHook hook = context.getBean(KeyDestructionHook.class);
          assertThat(hook).isInstanceOf(KeyDestroyedEventHook.class);
          assertThat(field(context.getBean(KeyDestruction.class), "hook")).isSameAs(hook);
          assertThat(field(context.getBean(KeyDestruction.class), "tenants"))
              .isSameAs(context.getBean(TenantContext.class));
          List<?> checks =
              (List<?>) field(context.getBean(DestructionVerifier.class), "extraChecks");
          assertThat(checks).hasExactlyElementsOfTypes(DestroyedKeyEventCheck.class);
          AuditTrail trail = context.getBean(AuditTrail.class);
          assertThat(trail).isInstanceOf(JdbcAuditTrail.class);
          assertThat(field(trail, "catalog").getClass().getName())
              .isEqualTo("io.github.okeimind.audit.internal.StandardEventCatalog");
        });
  }

  @Test
  void outsideTheWorkerThereIsNoDestructionHookNorItemThree() {
    runner()
        .withPropertyValues("spring.profiles.active=api")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(KeyDestructionHook.class);
          assertThat(context).doesNotHaveBean(DestructionVerifier.Check.class);
          assertThat(field(context.getBean(AuditTrail.class), "catalog").getClass().getName())
              .isEqualTo("io.github.okeimind.audit.internal.StandardEventCatalog");
        });
  }

  private static Object field(Object target, String name) throws ReflectiveOperationException {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  /** Contexto de tenant que a ligação nunca chama. */
  static final class UnusedTenantContext implements TenantContext {

    @Override
    public <T extends @Nullable Object> T call(TenantScope scope, TransactionCallback<T> work) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T extends @Nullable Object> T call(
        TenantScope scope, TransactionDefinition transaction, TransactionCallback<T> work) {
      throw new UnsupportedOperationException();
    }

    @Override
    public TenantScope currentScope() {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T extends @Nullable Object> T switchScope(
        TenantScope scope, java.util.function.Supplier<T> work) {
      throw new UnsupportedOperationException("the scope switch is only for the ops tool");
    }
  }
}
