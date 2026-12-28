package ru.tripmind.agent;

/** Модель предлагает решение, но ничего не исполняет и не пишет в БД. */
@FunctionalInterface
public interface AiClient {
    AgentDecision decide(AgentInput input);
}
