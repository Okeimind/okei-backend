package archfixtures.secretcompare.iam.internal;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Isca: recorta o segredo do cabeçalho e o compara como texto. */
public class TextSecretParser {

  private static final Pattern KEY = Pattern.compile("Bearer ak_live_([0-9a-f]{32})\\.(.+)");

  boolean check(String header, String expectedSecret) {
    Matcher matcher = KEY.matcher(header);
    return matcher.matches() && matcher.group(2).equals(expectedSecret);
  }
}
