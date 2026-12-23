package io.github.okeimind.webhooks;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Aplicação Spring dos testes do outbox, com a configuração automática real, conectada com um papel
 * de runtime e com o relógio simulado.
 */
record OutboxApp(
    ConfigurableApplicationContext context,
    TenantContext tenants,
    AuditTrail trail,
    OutboxWriter outbox,
    JdbcTemplate jdbc,
    DataSource dataSource,
    MutableClock clock) {

  /** Instante inicial dos relógios simulados. */
  static final Instant START = Instant.parse("2026-12-12T10:00:00Z");

  /** Aplicação com a configuração automática real, sem varredura de componentes. */
  @EnableAutoConfiguration
  static class OutboxApplication {}

  static OutboxApp start(MigratedPostgres database, String role, int poolSize) throws SQLException {
    return start(database.container().getJdbcUrl(), database, role, poolSize);
  }

  /** Sobe a aplicação com a URL dada, que pode passar por um proxy. */
  static OutboxApp start(String jdbcUrl, MigratedPostgres database, String role, int poolSize)
      throws SQLException {
    return start(jdbcUrl, database, role, poolSize, OutboxApplication.class);
  }

  static OutboxApp start(
      String jdbcUrl, MigratedPostgres database, String role, int poolSize, Class<?>... sources)
      throws SQLException {
    MutableClock clock = new MutableClock(START, ZoneOffset.UTC);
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
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + role,
                "--spring.datasource.password=" + database.passwordOf(role),
                "--spring.datasource.hikari.maximum-pool-size=" + poolSize,
                "--spring.datasource.hikari.minimum-idle=1");
    return new OutboxApp(
        context,
        context.getBean(TenantContext.class),
        context.getBean(AuditTrail.class),
        context.getBean(OutboxWriter.class),
        context.getBean(JdbcTemplate.class),
        context.getBean(DataSource.class),
        clock);
  }

  /** Cria a cabeça do envelope numa transação própria do contexto de tenant. */
  void startChain(TenantScope tenant, AuditScope scope) {
    tenants.run(tenant, status -> trail.startChain(scope));
  }

  /** Acrescenta à trilha e grava o outbox na mesma transação, com o ator declarado. */
  OutboxEvent appendAndOutbox(
      TenantScope tenant,
      AuditActor actor,
      AuditScope scope,
      String type,
      Map<String, ? extends @Nullable Object> data,
      OutboxPayload payload) {
    return tenants.call(
        tenant,
        status ->
            ActorContext.call(
                actor,
                () -> {
                  AppendedEvent appended = trail.append(scope, type, data);
                  return outbox.outbox(appended, payload);
                }));
  }

  /** Só a trilha, numa transação própria. */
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
