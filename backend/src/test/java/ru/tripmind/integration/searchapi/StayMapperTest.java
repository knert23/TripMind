package ru.tripmind.integration.searchapi;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import ru.tripmind.planning.port.StayPort;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Currency;

import static org.junit.jupiter.api.Assertions.*;

class StayMapperTest {
    private final StayMapper mapper = new StayMapper();
    private final JsonMapper json = new JsonMapper();

    @Test
    void doesNotUseNightlyRateAsTripTotal() {
        var hotel = json.readTree("""
                {"name": "Sample", "rate_per_night": {"extracted_price": 29}}
                """);
        assertTrue(mapper.hotel(hotel).isEmpty());
    }

    @Test
    void doesNotTreatAnUnknownTaxAsZero() {
        var apartment = json.readTree("""
                {"title": "Sample", "price": {"extracted_total_price": 345}}
                """);
        assertTrue(mapper.apartment(apartment).isEmpty());
    }

    @Test
    void typedHotelUsesTotalNotNightlyOrBeforeTaxAndKeepsUnknownRatingExplicit() {
        var query = new StayPort.Query("TR:IST", "Стамбул", LocalDate.of(2027, 6, 10),
                LocalDate.of(2027, 6, 17), 2, StayPort.Type.HOTEL, Currency.getInstance("USD"));
        var property = (tools.jackson.databind.node.ObjectNode) json.readTree("""
                {"property_token":"fixture-property","type":"hotel","name":"Unit Hotel",
                 "check_in_date":"2027-6-10","check_out_date":"2027-06-17",
                 "total_price":{"extracted_price":179.00,"extracted_price_before_taxes":155},
                 "price_per_night":{"extracted_price":25}}
                """);
        var offer = mapper.hotelOffer(property, query).orElseThrow();
        assertEquals(0, new BigDecimal("179.00").compareTo(offer.stayTotal().amount()));
        assertNull(offer.rating());
        assertEquals("Нет оценки", StayMapper.hotelRatingLabel(offer.rating()));

        property.put("currency", "EUR");
        assertTrue(mapper.hotelOffer(property, query).isEmpty());
        property.remove("currency");
        property.put("check_out_date", "2027-06-18");
        assertTrue(mapper.hotelOffer(property, query).isEmpty());
    }
}
