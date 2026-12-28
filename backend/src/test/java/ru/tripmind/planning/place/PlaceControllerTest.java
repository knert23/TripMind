package ru.tripmind.planning.place;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PlaceControllerTest {
    @Test
    void exposesOnlyStablePublicCityLabelsWithoutSession() throws Exception {
        var directory = new PlaceDirectory(JsonMapper.builder().build());
        var mvc = MockMvcBuilders.standaloneSetup(new PlaceController(directory)).build();
        mvc.perform(get("/api/v1/places/cities"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cities.length()").value(directory.allCities().size()))
                .andExpect(jsonPath("$.cities[?(@.id == 'RU:PEE')].name").value("Пермь"))
                .andExpect(jsonPath("$.cities[?(@.id == 'VN:HAN')].countryCode").value("VN"))
                .andExpect(jsonPath("$.cities[*].airportCodes").isEmpty())
                .andExpect(jsonPath("$.cities[*].center").isEmpty())
                .andExpect(jsonPath("$.cities[*].timeZone").isEmpty());
    }
}
