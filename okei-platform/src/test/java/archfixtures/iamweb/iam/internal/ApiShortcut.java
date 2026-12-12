package archfixtures.iamweb.iam.internal;

import archfixtures.iamweb.api.ApiErrors;

public class ApiShortcut {
  Object errors() {
    return new ApiErrors();
  }
}
