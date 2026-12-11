package io.github.okeimind.archfixtures.validatordeps.validator.web;

import io.github.okeimind.archfixtures.validatordeps.validator.DocumentValidator;
import org.springframework.stereotype.Controller;

@Controller
public class ValidationPageController {

  private final DocumentValidator validator = new DocumentValidator();
}
