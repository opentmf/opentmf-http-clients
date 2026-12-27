package org.opentmf.client.starter;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.opentmf.client.starter.reactive.ReactiveClientRegistrar;
import org.opentmf.client.starter.rest.ApacheRestClientFactory;
import org.opentmf.client.starter.rest.JdkRestClientFactory;
import org.opentmf.client.starter.rest.RestClientRegistrar;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DeferredImportSelector;
import org.springframework.context.annotation.Import;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * Each registrar is conditioned on ITS OWN module's presence, not only on the Spring class it
 * builds. A servlet-only adopter whose classpath carries spring-webflux through a third party
 * (Spring AI's Ollama module, 2026-09-06) must boot without opentmf-http-clients-reactive — and
 * a reactive-only adopter without opentmf-http-clients-rest. Before the fix the registrar class
 * was loaded for bean introspection and died with NoClassDefFoundError on its module imports.
 *
 * <p>Both halves of a real start are needed to see a missing module. The auto-configuration is
 * imported by its class name, as Spring Boot does it, so Spring reads it and the supertypes of what
 * it imports from their {@code .class} resources; registered as a class, they are read by
 * reflection from the test's own class loader, which has every module. And the module's resources
 * are hidden along with its classes. Without both, an application with only the reactive starter
 * started here and not in reality.</p>
 */
class RegistrarConditionsIT {

  @Configuration
  static class WebClientOnlyInfra {

    @Bean
    WebClient.Builder webClientBuilder() {
      return WebClient.builder();
    }
  }

  /** Imports the auto-configuration by name, after the application's own configuration. */
  @Configuration
  @Import(AutoConfigurationByName.class)
  static class ImportedByName {
  }

  static class AutoConfigurationByName implements DeferredImportSelector {

    @Override
    public String[] selectImports(AnnotationMetadata importingClassMetadata) {
      return new String[] {OpentmfHttpClientsAutoConfiguration.class.getName()};
    }
  }

  private final ApplicationContextRunner runner = new ApplicationContextRunner()
      .withUserConfiguration(ImportedByName.class)
      .withPropertyValues(
          "opentmf.client-type=jdk",
          "opentmf.http-clients.catalog.base-url=http://localhost:9999");

  @Test
  void webfluxOnClasspath_withoutTheReactiveModule_bootsWithRestClientsOnly() {
    runner
        .withUserConfiguration(WebClientOnlyInfra.class)
        .withClassLoader(without("org.opentmf.client.reactive"))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(ReactiveClientRegistrar.class);
          assertThat(context).hasBean("catalogRestClient");
          assertThat(context).doesNotHaveBean("catalogRestTemplate");
        });
  }

  /**
   * Spring Framework 8.0 removes {@code RestTemplate}: the synchronous clients are conditioned on
   * {@code RestClient} and the rest module, so they boot without it.
   */
  @Test
  void withoutSpringsRestTemplateClass_theSynchronousClientsBoot() {
    runner
        .withUserConfiguration(WebClientOnlyInfra.class)
        .withClassLoader(new FilteredClassLoader("org.springframework.web.client.RestTemplate"))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).hasSingleBean(RestClientRegistrar.class);
          assertThat(context).hasBean("catalogRestClient");
          assertThat(context).hasBean("catalogTokenService");
        });
  }

  @Test
  void restClientOnClasspath_withoutTheRestModule_bootsWithReactiveClientsOnly() {
    runner
        .withUserConfiguration(WebClientOnlyInfra.class)
        .withPropertyValues("opentmf.client-type=netty")
        .withClassLoader(without("org.opentmf.client.rest"))
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(RestClientRegistrar.class);
          assertThat(context).doesNotHaveBean(JdkRestClientFactory.class);
          assertThat(context).doesNotHaveBean(ApacheRestClientFactory.class);
          assertThat(context).hasBean("catalogWebClient");
        });
  }

  @Test
  void withTheRestModule_bothBackendsAreRegistered() {
    runner
        .withUserConfiguration(WebClientOnlyInfra.class)
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).hasSingleBean(JdkRestClientFactory.class);
          assertThat(context).hasSingleBean(ApacheRestClientFactory.class);
        });
  }

  /** Hides a module's classes from class loading and from resource lookup. */
  private static ClassLoader without(String modulePackage) {
    return new FilteredClassLoader(
        name -> name.replace('/', '.').startsWith(modulePackage + "."));
  }
}
