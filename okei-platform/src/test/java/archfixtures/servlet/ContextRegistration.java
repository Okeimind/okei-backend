package archfixtures.servlet;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import org.springframework.web.context.support.HttpRequestHandlerServlet;

/** Isca: registro pelo contexto de servlets, sem criar o servlet nem usar o Tomcat. */
public class ContextRegistration {

  void add(ServletContext servlets) throws ServletException {
    servlets.addServlet("named", HttpRequestHandlerServlet.class).addMapping("/v1/named/*");
    servlets.addJspFile("page", "/page.jsp");
    servlets.createServlet(HttpRequestHandlerServlet.class);
  }
}
