package archfixtures.contextsql.tenancy.internal;

/** Cumpre a regra: o tenancy é o único pacote que fala com o contexto. */
public class ContextOpener {

  static final String OPEN = "SELECT public.open_tenant_context(?, ?, ?, ?)";

  static final String SET_CONFIG = "SELECT set_config('app.scope', 'org', true)";

  static final String SET_LOCAL = "SET LOCAL app.scope = 'org'";

  static final String SET_SESSION = "SET SESSION app.scope = 'org'";

  static final String SET_PLAIN = "SET app.scope = 'org'";

  static final String PG_SETTINGS = "SELECT setting FROM pg_settings WHERE name = 'app.scope'";
}
