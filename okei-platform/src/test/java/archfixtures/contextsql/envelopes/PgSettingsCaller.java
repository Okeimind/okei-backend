package archfixtures.contextsql.envelopes;

/** Isca: grava variável de contexto pela visão de configurações. */
public class PgSettingsCaller {

  static final String UPDATE = "UPDATE pg_settings SET setting = 'org' WHERE name = 'app.scope'";
}
