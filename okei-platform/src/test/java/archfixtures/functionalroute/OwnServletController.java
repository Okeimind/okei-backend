package archfixtures.functionalroute;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.Controller;

/** Isca: a interface antiga de controller do Spring MVC. */
public class OwnServletController implements Controller {

  @Override
  public @Nullable ModelAndView handleRequest(
      HttpServletRequest request, HttpServletResponse response) {
    return null;
  }
}
