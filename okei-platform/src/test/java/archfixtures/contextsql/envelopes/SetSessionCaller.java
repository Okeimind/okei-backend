package archfixtures.contextsql.envelopes;

/** Isca: grava variável de contexto na sessão, fora do tenancy, com o comando em duas linhas. */
public class SetSessionCaller {

  static final String SET =
      """
      SET
        SESSION app.scope = 'org'
      """;
}
