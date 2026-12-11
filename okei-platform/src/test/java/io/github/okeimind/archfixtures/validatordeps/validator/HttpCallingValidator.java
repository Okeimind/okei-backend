package io.github.okeimind.archfixtures.validatordeps.validator;

import java.net.http.HttpClient;

/** Isca: usa um cliente HTTP de saída. */
public class HttpCallingValidator {

  private final HttpClient client = HttpClient.newHttpClient();
}
