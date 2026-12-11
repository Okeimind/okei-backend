package archfixtures.validatordeps.validator.web;

import archfixtures.validatordeps.validator.DocumentValidator;
import org.springframework.stereotype.Controller;

@Controller
public class ValidationPageController {

  private final DocumentValidator validator = new DocumentValidator();
}
