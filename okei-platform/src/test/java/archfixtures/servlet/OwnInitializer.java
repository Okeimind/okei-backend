package archfixtures.servlet;

import jakarta.servlet.ServletContext;
import org.springframework.boot.web.servlet.ServletContextInitializer;

/** Isca: classe que recebe o contexto do contêiner e registra o que quiser. */
public class OwnInitializer implements ServletContextInitializer {

  @Override
  public void onStartup(ServletContext servlets) {}
}
