package archfixtures.secretcompare.iam.internal;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Cumpre a regra: recorta o texto da chave sem comparar texto. */
public class QuietParser {

  private static final Pattern KEY = Pattern.compile("Bearer ak_live_([0-9a-f]{32})\\.(.+)");

  String keyId(String header) {
    Matcher matcher = KEY.matcher(header);
    return matcher.matches() ? matcher.group(1) : "";
  }
}
