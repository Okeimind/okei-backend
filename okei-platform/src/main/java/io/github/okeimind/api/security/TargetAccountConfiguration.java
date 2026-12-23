package io.github.okeimind.api.security;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Liga o {@link TargetAccountInterceptor} em toda a {@code /v1}, só no perfil {@code api}. */
@Configuration(proxyBeanMethods = false)
@Profile("api")
public class TargetAccountConfiguration implements WebMvcConfigurer {

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(new TargetAccountInterceptor()).addPathPatterns("/v1/**");
  }
}
