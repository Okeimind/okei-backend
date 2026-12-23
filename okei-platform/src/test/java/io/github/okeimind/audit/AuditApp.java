package io.github.okeimind.audit;

import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.SQLException;
import java.time.ZoneOffset;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Aplicação Spring dos testes da trilha, com a configuração automática real, conectada com um papel
 * de runtime e com o relógio simulado.
 */
record AuditApp(
    ConfigurableApplicationContext context,
    TenantContext tenants,
    AuditTrail trail,
    JdbcTemplate jdbc,
    MutableClock clock) {

  /** Aplicação com a configuração automática real, sem varredura de componentes. */
  @EnableAutoConfiguration
  static class AuditApplication {}

  /**
   * Aplicação real com a trilha do catálogo livre ({@code FreePayloads}), para os testes da
   * mecânica da cadeia, que gravam payloads fora do catálogo.
   */
  @EnableAutoConfiguration
  static class FreePayloadApplication {

    @org.springframework.context.annotation.Bean
    static org.springframework.beans.factory.config.BeanPostProcessor freePayloadTrail(
        org.springframework.beans.factory.ObjectProvider<
                io.github.okeimind.audit.internal.ChainWriter>
            writer) {
      return io.github.okeimind.audit.internal.FreePayloads.replacingTheTrail(writer);
    }
  }

  static AuditApp start(
      PostgreSQLContainer postgres, MigratedPostgres database, String role, int poolSize)
      throws SQLException {
    return start(postgres, database, role, poolSize, AuditApplication.class);
  }

  /** Sobe a aplicação com as classes de configuração dadas, que trazem beans de teste. */
  static AuditApp start(
      PostgreSQLContainer postgres,
      MigratedPostgres database,
      String role,
      int poolSize,
      Class<?>... sources)
      throws SQLException {
    MutableClock clock = new MutableClock(AuditFixtures.START, ZoneOffset.UTC);
    ConfigurableApplicationContext context =
        new SpringApplicationBuilder(sources)
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .initializers(initialized -> {
              initialized.getBeanFactory().registerSingleton("clock", clock);
              initialized
                  .getBeanFactory()
                  .registerSingleton("uuidV7Generator", new UuidV7Generator(clock));
            })
            .run(
                "--spring.autoconfigure.exclude=",
                "--spring.flyway.enabled=false",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + role,
                "--spring.datasource.password=" + database.passwordOf(role),
                "--spring.datasource.hikari.maximum-pool-size=" + poolSize,
                "--spring.datasource.hikari.minimum-idle=" + poolSize);
    return new AuditApp(
        context,
        context.getBean(TenantContext.class),
        context.getBean(AuditTrail.class),
        context.getBean(JdbcTemplate.class),
        clock);
  }

  /** Cria a cabeça do escopo numa transação própria do contexto de tenant. */
  void startChain(TenantScope tenant, AuditScope scope) {
    tenants.run(tenant, status -> trail.startChain(scope));
  }

  /** Acrescenta um evento numa transação própria, com o ator declarado. */
  AppendedEvent append(
      TenantScope tenant,
      AuditActor actor,
      AuditScope scope,
      String type,
      Map<String, ? extends @Nullable Object> data) {
    return tenants.call(
        tenant, status -> ActorContext.call(actor, () -> trail.append(scope, type, data)));
  }

  void close() {
    context.close();
  }
}
