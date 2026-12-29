package org.opentmf.client.starter;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Exposes {@link ClientMeters} when Micrometer is on the classpath and a {@link MeterRegistry}
 * bean exists. Without the bean the clients are built exactly as without Micrometer.
 *
 * @since 3.1.0
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
public class ClientMetersConfiguration {

  @Bean
  @ConditionalOnBean(MeterRegistry.class)
  public ClientMeters opentmfClientMeters(MeterRegistry meterRegistry) {
    return new ClientMeters(meterRegistry);
  }
}
