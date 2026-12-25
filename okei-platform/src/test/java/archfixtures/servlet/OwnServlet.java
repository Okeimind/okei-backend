package archfixtures.servlet;

import jakarta.servlet.Servlet;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.jspecify.annotations.Nullable;

/** Isca: implementação direta da interface. */
public class OwnServlet implements Servlet {

  @Override
  public void init(ServletConfig config) {}

  @Override
  public @Nullable ServletConfig getServletConfig() {
    return null;
  }

  @Override
  public void service(ServletRequest request, ServletResponse response) {}

  @Override
  public String getServletInfo() {
    return "";
  }

  @Override
  public void destroy() {}
}
