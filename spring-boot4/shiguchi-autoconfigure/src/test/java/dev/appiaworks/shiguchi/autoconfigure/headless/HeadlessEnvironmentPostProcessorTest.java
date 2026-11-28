package dev.appiaworks.shiguchi.autoconfigure.headless;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

@DisplayName("HeadlessEnvironmentPostProcessor")
class HeadlessEnvironmentPostProcessorTest {

    private final HeadlessEnvironmentPostProcessor processor = new HeadlessEnvironmentPostProcessor();

    private static SpringApplication app(WebApplicationType type) {
        SpringApplication application = new SpringApplication(Object.class);
        application.setWebApplicationType(type);
        return application;
    }

    @Test
    @DisplayName("GIVEN setWebApplicationType(NONE) WHEN processed SHOULD default the gateway's WebFlux server to off")
    void given_noneApplication_when_processed_should_disableScgServer() {
        StandardEnvironment env = new StandardEnvironment();

        processor.postProcessEnvironment(env, app(WebApplicationType.NONE));

        assertThat(env.getProperty(HeadlessEnvironmentPostProcessor.SCG_ENABLED))
                .isEqualTo("false");
        assertThat(env.getPropertySources()
                        .precedenceOf(env.getPropertySources().get(HeadlessEnvironmentPostProcessor.NAME)))
                .isEqualTo(env.getPropertySources().size() - 1);
    }

    @Test
    @DisplayName("GIVEN spring.main.web-application-type=none on a reactive application WHEN processed SHOULD default"
            + " the server to off")
    void given_noneProperty_when_processed_should_disableScgServer() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources()
                .addFirst(new MapPropertySource("test", Map.of("spring.main.web-application-type", " NONE ")));

        processor.postProcessEnvironment(env, app(WebApplicationType.REACTIVE));

        assertThat(env.getProperty(HeadlessEnvironmentPostProcessor.SCG_ENABLED))
                .isEqualTo("false");
    }

    @Test
    @DisplayName("GIVEN a headless application with the property set explicitly WHEN processed SHOULD keep the explicit"
            + " value")
    void given_explicitValue_when_processed_should_keepIt() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources()
                .addFirst(new MapPropertySource("test", Map.of(HeadlessEnvironmentPostProcessor.SCG_ENABLED, "true")));

        processor.postProcessEnvironment(env, app(WebApplicationType.NONE));

        assertThat(env.getProperty(HeadlessEnvironmentPostProcessor.SCG_ENABLED))
                .isEqualTo("true");
    }

    @Test
    @DisplayName("GIVEN a reactive application WHEN processed SHOULD add nothing")
    void given_reactiveApplication_when_processed_should_addNothing() {
        StandardEnvironment env = new StandardEnvironment();

        processor.postProcessEnvironment(env, app(WebApplicationType.REACTIVE));

        assertThat(env.getPropertySources().contains(HeadlessEnvironmentPostProcessor.NAME))
                .isFalse();
        assertThat(env.getProperty(HeadlessEnvironmentPostProcessor.SCG_ENABLED))
                .isNull();
    }

    @Test
    @DisplayName("GIVEN a headless application WHEN processed twice SHOULD add the defaults once")
    void given_processedTwice_when_processed_should_addOnce() {
        StandardEnvironment env = new StandardEnvironment();
        int before = env.getPropertySources().size();

        processor.postProcessEnvironment(env, app(WebApplicationType.NONE));
        processor.postProcessEnvironment(env, app(WebApplicationType.NONE));

        assertThat(env.getPropertySources().size()).isEqualTo(before + 1);
    }
}
