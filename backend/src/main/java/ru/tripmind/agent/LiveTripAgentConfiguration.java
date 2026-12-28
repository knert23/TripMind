package ru.tripmind.agent;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import java.util.function.Supplier;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import tools.jackson.databind.json.JsonMapper;

/** Нет OAuth и сетевых действий при создании конфигурации. */
@Configuration(proxyBeanMethods = true)
@Profile("dev & !test & !demo")
@ConditionalOnProperty(prefix = "tripmind.agent", name = "mode", havingValue = "gigachat")
class LiveTripAgentConfiguration {
    @Bean
    LiveTripExtractor liveTripExtractor(JsonMapper mapper, Environment env) {
        var client = toolClient(mapper, env);
        return extractor(env,client);
    }

    @Bean
    GigaChatAiClient toolClient(JsonMapper mapper, Environment env) {
        Supplier<String> tokens = () -> System.getenv("TRIPMIND_GIGACHAT_ACCESS_TOKEN");
        if (env.getProperty("TRIPMIND_DOCKER_LIVE", Boolean.class, false)) {
            tokens = GigaChatTokenSource.create(env.getRequiredProperty("GIGACHAT_AUTHORIZATION_KEY"),
                    env.getProperty("GIGACHAT_SCOPE", "GIGACHAT_API_PERS"), mapper);
        }
        return new GigaChatAiClient(GigaChatAiClient.CANDIDATE_MODEL, tokens,
                GigaChatAiClient.DEFAULT_TIMEOUT, mapper);
    }

    private LiveTripExtractor extractor(Environment env, GigaChatAiClient client) {
        if (env.getProperty("TRIPMIND_AGENT_DIALOGUE", Boolean.class, false)) {
            return new LiveTripExtractor() {
                public boolean conversational() { return true; }
                public AgentDecision decide(AgentInput input) { return client.extractWithFunctions(input); }
            };
        }
        return client::verifyPrepared;
    }
}
