package archfixtures.iamweb.iam;

import java.util.regex.Pattern;

public class KeyFormat {
  static final Pattern KEY = Pattern.compile("^ak_(live|test)_[0-9a-f]{32}\\.[A-Za-z0-9_-]{43}$");

  boolean matches(String text) {
    return KEY.matcher(text).matches();
  }
}
