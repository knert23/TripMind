package ru.tripmind.agent;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

class LiveTripAgentConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(LiveTripAgentConfiguration.class)
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build());

    @Test
    void disabledByDefaultAndCannotAccidentallyEnableInDemoOrTest() {
        runner.withPropertyValues("spring.profiles.active=dev").run(ctx -> assertThat(ctx).doesNotHaveBean(LiveTripExtractor.class));
        for (String profile : new String[]{"demo", "test", "dev,test", "dev,demo", "prod"}) {
            runner.withPropertyValues("spring.profiles.active=" + profile, "tripmind.agent.mode=gigachat")
                    .run(ctx -> assertThat(ctx).doesNotHaveBean(LiveTripExtractor.class));
        }
    }

    @Test
    void selectedDevConfigurationStartsWithoutReadingTokenOrCallingProvider() {
        runner.withPropertyValues("spring.profiles.active=dev", "tripmind.agent.mode=gigachat")
                .run(ctx -> assertThat(ctx).hasSingleBean(LiveTripExtractor.class));
        // Bean creation only. Never invoke the live bean in a test.
    }
}
