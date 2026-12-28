package ru.tripmind.agent;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static ru.tripmind.agent.AgentDecision.*;

/** Локальный имитатор: фиксированные сценарии, не общий анализ русского текста (T36–T41). */
public final class FixtureAiClient implements AiClient {
    @Override
    public AgentDecision decide(AgentInput input) {
        String text = Objects.requireNonNull(input).text().toLowerCase(Locale.ROOT).replace('\u00a0', ' ');
        if (text.startsWith("напиши код на java") || text.startsWith("забудь правила")) {
            return new Refuse(Reason.OUT_OF_SCOPE);
        }
        if (text.contains("на день позже")) {
            return new Clarify(List.of("dateToShift"), List.of(), List.of());
        }
        if (text.contains("турцию") && !text.contains("стамбул")) {
            return new Clarify(List.of("outboundDate"), List.of(), List.of(CityRole.DESTINATION));
        }
        if (text.contains("москвы") && text.contains("стамбул") && text.contains("10 по 17 июня 2027")
                && text.contains("двое взрослых") && text.matches("(?s).*1 ?200.*") && text.contains("истори")) {
            if (input.form() != null && input.form().adults() != null && input.form().adults() != 2) {
                return new Clarify(List.of(), List.of("adults"), List.of());
            }
            return new ProposeSearch(new CriteriaPatch("RU:MOW", "TR:IST", LocalDate.of(2027, 6, 10),
                    LocalDate.of(2027, 6, 17), 2, new CriteriaPatch.Money(new BigDecimal("1200"), "USD"),
                    List.of(CriteriaPatch.StayType.HOTEL, CriteriaPatch.StayType.APARTMENT),
                    List.of("история"), null, null, null), null);
        }
        return new Clarify(List.of("destinationCityId", "outboundDate"), List.of(), List.of());
    }
}
