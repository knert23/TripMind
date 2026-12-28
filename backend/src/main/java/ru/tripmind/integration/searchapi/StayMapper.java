package ru.tripmind.integration.searchapi;

import org.springframework.stereotype.Component;
import ru.tripmind.planning.StayQuote;
import ru.tripmind.planning.port.ProviderPrice;
import ru.tripmind.planning.port.StayPort;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.Optional;

/** Переводит две структуры SearchAPI в общую модель для расчёта бюджета. */
@Component
public class StayMapper {
    public Optional<StayQuote> hotel(JsonNode property) {
        return read(property, "hotel", "Google Hotels", "/total_price/extracted_price");
    }

    public Optional<StayQuote> apartment(JsonNode property) {
        return read(property, "apartment", "Airbnb", "/price/extracted_total_with_taxes");
    }

    /** Типизированный отель для живого порта, после проверки периода/валюты всей выдачи. */
    Optional<StayPort.Offer> hotelOffer(JsonNode property, StayPort.Query query) {
        if (property == null || !property.isObject()
                || property.has("type") && !"hotel".equalsIgnoreCase(property.path("type").asString(""))
                || property.has("check_in_date") && !SearchApiHotels.sameDate(property.path("check_in_date"), query.checkIn())
                || property.has("check_out_date") && !SearchApiHotels.sameDate(property.path("check_out_date"), query.checkOut())
                || property.has("currency") && !SearchApiHotels.sameCurrency(property.path("currency"), query.currency())) {
            return Optional.empty();
        }
        JsonNode pricing = property.path("total_price");
        if (!pricing.isObject() || pricing.has("currency")
                && !SearchApiHotels.sameCurrency(pricing.path("currency"), query.currency())) {
            return Optional.empty();
        }
        var amount = money(pricing.path("extracted_price"));
        String id = property.path("property_token").asString(property.path("id").asString("")).strip();
        String name = property.path("name").asString(property.path("title").asString("")).strip();
        if (amount.isEmpty() || id.isBlank() || id.length() > 1024 || name.isBlank() || name.length() > 240) {
            return Optional.empty();
        }
        JsonNode review = property.path("rating");
        BigDecimal rating = review.isNumber() ? review.decimalValue() : null;
        if (rating != null && (rating.signum() <= 0 || rating.compareTo(BigDecimal.valueOf(5)) > 0)) rating = null;
        return Optional.of(new StayPort.Offer("Google Hotels", id, name, StayPort.Type.HOTEL,
                query.checkIn(), query.checkOut(), rating, new ProviderPrice(amount.orElseThrow(), query.currency())));
    }

    public static String hotelRatingLabel(BigDecimal rating) {
        return rating == null ? "Нет оценки" : rating.stripTrailingZeros().toPlainString();
    }

    private static Optional<BigDecimal> money(JsonNode price) {
        if (!price.isNumber()) return Optional.empty();
        var amount = price.decimalValue();
        var normalized = amount.stripTrailingZeros();
        // Полный итог должен помещаться в принятую в TripMind модель денег numeric(19,2).
        if (normalized.signum() <= 0 || normalized.scale() > 2
                || (long) normalized.precision() - normalized.scale() > 17) return Optional.empty();
        return Optional.of(amount);
    }

    Optional<StayPort.Offer> apartmentOffer(JsonNode property, StayPort.Query query, boolean confirmedFilters) {
        if (property == null || !property.isObject() || !entireApartment(property, confirmedFilters)
                || !SearchApiAirbnb.optionalDate(property, "check_in_date", query.checkIn())
                || !SearchApiAirbnb.optionalDate(property, "check_out_date", query.checkOut())
                || !SearchApiAirbnb.optionalAdults(property, query.adults())
                || !SearchApiAirbnb.bookingMatches(property, query)
                || property.has("currency")
                        && !SearchApiAirbnb.sameCurrency(property.path("currency"), query.currency())) {
            return Optional.empty();
        }
        String id = property.path("id").asString("").strip();
        String name = property.path("title").asString("").strip();
        if (id.isBlank() || id.length() > 1024 || name.isBlank() || name.length() > 240) {
            return Optional.empty();
        }
        var price = property.path("price");
        if (price.has("currency") && !SearchApiAirbnb.sameCurrency(price.path("currency"), query.currency())) {
            return Optional.empty();
        }
        long nights = java.time.temporal.ChronoUnit.DAYS.between(query.checkIn(), query.checkOut());
        if (price.has("extracted_qualifier")) {
            var qualifier = price.path("extracted_qualifier");
            if (!qualifier.isIntegralNumber() || !qualifier.canConvertToLong() || qualifier.longValue() != nights) {
                return Optional.empty();
            }
        }
        var total = money(price.path("extracted_total_with_taxes"))
                .map(amount -> new ProviderPrice(amount, query.currency())).orElse(null);
        var review = property.path("rating");
        BigDecimal rating = review.isNumber() ? review.decimalValue() : null;
        if (rating != null && (rating.signum() <= 0 || rating.compareTo(BigDecimal.valueOf(5)) > 0)) rating = null;
        // Не подставлять total_price, ночной тариф или предполагаемый налог вместо полного итога.
        return Optional.of(new StayPort.Offer("Airbnb", id, name, StayPort.Type.APARTMENT,
                query.checkIn(), query.checkOut(), rating, total));
    }

    public static String apartmentRatingLabel(BigDecimal rating) {
        return hotelRatingLabel(rating);
    }

    private static boolean entireApartment(JsonNode property, boolean confirmedFilters) {
        var description = property.path("description").asString("").strip().toLowerCase(java.util.Locale.ROOT);
        if (description.matches("(?s)^(?:(?:private|shared|hotel|hostel) +)?room(?:\\b|$).*")
                || description.startsWith("комната") || description.startsWith("номер в")) {
            return false;
        }
        var roomType = property.path("room_type").asString("").strip().toLowerCase(java.util.Locale.ROOT);
        boolean explicitWhole = java.util.Set.of("entire home/apt", "entire home", "entire_home",
                "entire rental unit", "entire apartment").contains(roomType);
        var category = property.path("property_type").asString("").strip();
        if (property.has("room_type") && !explicitWhole
                || property.has("property_type") && !"apartment".equalsIgnoreCase(category)) return false;
        if (!property.has("type")) return confirmedFilters || explicitWhole && "apartment".equalsIgnoreCase(category);
        var type = property.path("type").asString("").strip().toLowerCase(java.util.Locale.ROOT);
        return switch (type) {
            case "entire rental unit", "entire apartment" -> true;
            case "entire_home", "entire home", "apartment" -> confirmedFilters;
            default -> false;
        };
    }

    private Optional<StayQuote> read(JsonNode property, String type, String source, String pricePath) {
        var total = property.at(pricePath);
        // В макете поддержан числовой итог. При его отсутствии нельзя считать
        // жильё бесплатным или подставлять стоимость одной ночи вместо полной.
        if (!total.isNumber() || total.decimalValue().signum() <= 0) {
            return Optional.empty();
        }
        var name = property.path("name").asString(property.path("title").asString(""));
        if (name.isBlank()) {
            return Optional.empty();
        }
        var rating = property.path("rating").asString(type.equals("hotel") ? "Нет оценки" : "—");
        var stay = new StayQuote.Stay(type, name, source, rating);
        return Optional.of(new StayQuote(stay, total.decimalValue()));
    }
}
