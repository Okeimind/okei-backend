package io.github.okeimind.api.security;

import javax.sql.DataSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** O controller e o repositório da listagem paginada da isca de tenant. */
@TestConfiguration(proxyBeanMethods = false)
@Import(PagedBaitTestController.class)
class PagedBaitTestConfiguration {

  @Bean
  PagedBaitRepository pagedBaitRepository(DataSource dataSource) {
    return new PagedBaitRepository(dataSource);
  }
}
