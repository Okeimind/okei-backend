package archfixtures.credentiallookup.iam.internal;

/** Isca que cumpre a regra: a chamada fica no {@code iam}. */
public class Lookup {

  static final String SQL = "SELECT id FROM public.resolve_credential(?)";
}
