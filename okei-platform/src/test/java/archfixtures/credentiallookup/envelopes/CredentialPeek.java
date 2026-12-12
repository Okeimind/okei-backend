package archfixtures.credentiallookup.envelopes;

/** Isca: módulo fora do {@code iam} que chama a função de localização da credencial. */
public class CredentialPeek {

  static final String SQL = "SELECT secret_sha256 FROM public.resolve_credential(?)";
}
