package ru.tripmind.planning;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class PriceBreakdownTest {
    @Test
    void sumsTheRoundTripAndAllNightsOnce() {
        var price = new PriceBreakdown(new BigDecimal("771"), new BigDecimal("179"), "USD");
        assertEquals(new BigDecimal("950.00"), price.getTotal());
    }

    @Test
    void keepsCents() {
        var price = new PriceBreakdown(new BigDecimal("771"), new BigDecimal("363.90"), "USD");
        assertEquals(new BigDecimal("1134.90"), price.getTotal());
    }

    @Test
    void rejectsUnsupportedCurrenciesAndInvalidPrices() {
        assertThrows(IllegalArgumentException.class,
                () -> new PriceBreakdown(BigDecimal.ONE, BigDecimal.ONE, "EUR"));
        assertThrows(IllegalArgumentException.class,
                () -> new PriceBreakdown(BigDecimal.ONE.negate(), BigDecimal.ONE, "USD"));
        assertThrows(NullPointerException.class,
                () -> new PriceBreakdown(null, BigDecimal.ONE, "USD"));
    }
}
