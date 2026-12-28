package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.Egypay;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/** The {@code egypay} health indicator when Spring Boot's health module is present. */
@AutoConfiguration(after = EgypayAutoConfiguration.class)
@ConditionalOnClass(name = "org.springframework.boot.health.contributor.HealthIndicator")
@ConditionalOnBean(Egypay.class)
public class EgypayHealthAutoConfiguration {
  @Bean
  @ConditionalOnMissingBean(name = "egypayHealthIndicator")
  public EgypayHealthIndicator egypayHealthIndicator(Egypay egypay) {
    return new EgypayHealthIndicator(egypay);
  }
}
