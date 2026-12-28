package ru.tripmind.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProviderClientConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ProviderClientConfiguration.class)
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build());

    @Test
    void defaultFixtureDoesNotCreateAnyProviderTransport() {
        runner.withPropertyValues("spring.profiles.active=dev")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBeansOfType(ProviderClients.class).isEmpty());
                });
    }

    @Test
    void demoAndTestRemainOfflineEvenWithExplicitLiveModeAndInvalidSecret() {
        for (String profile : new String[]{"demo", "test"}) {
            runner.withPropertyValues("spring.profiles.active=" + profile, "tripmind.providers.mode=live",
                            "SEARCHAPI_API_KEY=would be invalid if read")
                    .run(context -> {
                        assertNull(context.getStartupFailure());
                        assertTrue(context.getBeansOfType(ProviderClients.class).isEmpty());
                    });
        }
    }

    @Test
    void liveUsesExplicitEnvSettingsAndBuildsWithoutCallingProvider() {
        runner.withPropertyValues("spring.profiles.active=dev")
                .withInitializer(c -> c.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("localT19Test", Map.of(
                                "TRIPMIND_PROVIDERS_MODE", "live",
                                "TRIPMIND_PROVIDERS_SEARCHAPI_CONNECT_TIMEOUT_MS", "320",
                                "SEARCHAPI_API_KEY", "fixture-only-test-token"))))
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean(ProviderClients.class).searchApi());
                    assertNotNull(context.getBean(ProviderClients.class).frankfurter());
                });
    }

    @Test
    void invalidLiveEndpointCannotBecomeCredentialTargetAndIsNotEchoed() {
        runner.withPropertyValues("spring.profiles.active=dev", "tripmind.providers.mode=live",
                        "tripmind.providers.searchapi.url=https://outside.example/?x=fixture-only-test-token",
                        "SEARCHAPI_API_KEY=fixture-only-test-token")
                .run(context -> {
                    Throwable failure = context.getStartupFailure();
                    assertNotNull(failure);
                    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                        assertFalse(String.valueOf(cause.getMessage()).contains("fixture-only-test-token"));
                    }
                });
    }
}
