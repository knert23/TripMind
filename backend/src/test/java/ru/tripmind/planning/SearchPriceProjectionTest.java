package ru.tripmind.planning;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.tripmind.persistence.SearchOption;
import ru.tripmind.persistence.SearchOptionRepository;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class SearchPriceProjectionTest {
    @Test
    void searchPriceProjectionKeepsExactJsonNumberAfterReadingSnapshot() {
        var mapper = JsonMapper.builder().build();
        var option = mock(SearchOption.class);
        when(option.getId()).thenReturn(UUID.fromString("a32a32a5-407c-403e-b5e6-1d34a1385f42"));
        when(option.getTitle()).thenReturn("FX");
        when(option.getCheckedAt()).thenReturn(Instant.parse("2026-12-20T09:00:00Z"));
        when(option.getPriceSnapshot()).thenReturn("""
                {"status":"COMPLETE","exchangeRates":[{"from":"USD","to":"RUB",
                  "rate":90.250000000000000000000000000000000123,"on":"2026-12-20"}]}
                """);
        var projection = new SearchProjection(mapper, mock(SearchOptionRepository.class)).option(option);
        var rate = projection.path("price").path("exchangeRates").get(0).path("rate");
        assertEquals(new BigDecimal("90.250000000000000000000000000000000123"), rate.decimalValue());
        assertTrue(mapper.writeValueAsString(projection).contains("90.250000000000000000000000000000000123"));
    }
}
