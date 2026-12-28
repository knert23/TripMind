package ru.tripmind.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Только данные текущей поездки. Вызывающий сервис заранее проверяет владельца и очищает контекст. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AgentInput(String text, CriteriaPatch form, CriteriaPatch confirmedCriteria,
                         UUID selectedOptionId, List<PriorMessage> recentMessages,
                         List<VisibleOption> visibleOptions, List<CityCandidate> cityCandidates,
                         RecommendationContext recommendationContext, LocalDate referenceDate) {
    public AgentInput(String text, CriteriaPatch form, CriteriaPatch confirmedCriteria,
                      UUID selectedOptionId, List<PriorMessage> recentMessages,
                      List<VisibleOption> visibleOptions, List<CityCandidate> cityCandidates) {
        this(text, form, confirmedCriteria, selectedOptionId, recentMessages, visibleOptions, cityCandidates, null, null);
    }
    public AgentInput(String text, CriteriaPatch form, CriteriaPatch confirmedCriteria,
                      UUID selectedOptionId, List<PriorMessage> recentMessages,
                      List<VisibleOption> visibleOptions, List<CityCandidate> cityCandidates,
                      RecommendationContext recommendationContext) {
        this(text, form, confirmedCriteria, selectedOptionId, recentMessages, visibleOptions, cityCandidates,
                recommendationContext, null);
    }
    public AgentInput {
        Objects.requireNonNull(text);
        if (text.isBlank() || text.length() > 4000) throw new IllegalArgumentException("Некорректная реплика.");
        recentMessages = List.copyOf(recentMessages == null ? List.of() : recentMessages);
        visibleOptions = List.copyOf(visibleOptions == null ? List.of() : visibleOptions);
        cityCandidates = List.copyOf(cityCandidates == null ? List.of() : cityCandidates);
        if (recentMessages.size() > 16 || visibleOptions.size() > 3 || cityCandidates.size() > 30) {
            throw new IllegalArgumentException("Контекст агента превышает установленный предел.");
        }
        if (selectedOptionId != null && visibleOptions.stream().noneMatch(o -> selectedOptionId.equals(o.id()))) {
            throw new IllegalArgumentException("Выбранная карточка отсутствует в видимой выдаче.");
        }
    }

    public enum RecommendationStatus { PENDING, UNVERIFIED, VERIFIED }
    /** Server-supplied state, distinct from the user's confirmed destination and travel results. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecommendationContext(String country, String city, RecommendationStatus status) {
        public RecommendationContext {
            Objects.requireNonNull(status);
            if (!safeLocationName(country) || !safeLocationName(city))
                throw new IllegalArgumentException("Некорректный контекст рекомендации.");
        }
        private static boolean safeLocationName(String name) {
            return name != null && name.matches("(?U)[\\p{L}][\\p{L}\\p{M} .'’–-]{0,119}");
        }
    }

    public enum Role { USER, ASSISTANT }
    public record PriorMessage(Role role, String text) {
        public PriorMessage {
            Objects.requireNonNull(role);
            if (text == null || text.isBlank() || text.length() > 4000) {
                throw new IllegalArgumentException("Некорректная реплика контекста.");
            }
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VisibleOption(UUID id, List<Segment> outbound, List<Segment> inbound,
                                Stay stay, CriteriaPatch.Money total) {
        public VisibleOption {
            Objects.requireNonNull(id);
            outbound = List.copyOf(outbound == null ? List.of() : outbound);
            inbound = List.copyOf(inbound == null ? List.of() : inbound);
        }
    }
    public record Segment(String number, String from, String to, LocalDateTime departure, LocalDateTime arrival) {}
    public record Stay(String name, LocalDate checkIn, LocalDate checkOut, CriteriaPatch.Money total, BigDecimal rating) {}
    public record CityCandidate(String id, String name, String countryCode, String timeZone, List<String> airports) {
        public CityCandidate { airports = List.copyOf(airports == null ? List.of() : airports); }
    }
}
