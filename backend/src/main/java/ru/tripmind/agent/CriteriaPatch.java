package ru.tripmind.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Nullable поле означает «не передавать/не менять», не команду на очистку. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CriteriaPatch(String originCityId, String destinationCityId, LocalDate outboundDate,
                            LocalDate returnDate, Integer adults, Money budget, List<StayType> stayTypes,
                            List<String> interests, String originText, String destinationText,
                            Integer durationNights) {
    public CriteriaPatch {
        if (stayTypes != null) stayTypes = List.copyOf(stayTypes);
        if (interests != null) interests = List.copyOf(interests);
    }
    public record Money(BigDecimal amount, String currency) {}
    public enum StayType { HOTEL, APARTMENT }
}
