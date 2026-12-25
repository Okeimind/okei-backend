package archfixtures.servlet;

import java.util.function.Supplier;
import org.springframework.web.context.support.HttpRequestHandlerServlet;

/** Isca: cria um servlet de biblioteca por referência ao construtor. */
public class ServletFactory {

  Supplier<Object> servlet() {
    return HttpRequestHandlerServlet::new;
  }
}
