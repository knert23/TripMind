package ru.tripmind.demo;

import org.junit.jupiter.api.Test;
import ru.tripmind.integration.searchapi.StayMapper;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DemoControllerTest {
    @Test
    void exposesWholeTripTotalsAndNextDayArrival() throws Exception {
        var controller = new DemoController(new DemoCatalog(new StayMapper(), new JsonMapper()));
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get("/api/v1/demo/options"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.adults").value(2))
                .andExpect(jsonPath("$.options.length()").value(3))
                .andExpect(jsonPath("$.options[0].price.total").value(950.0))
                .andExpect(jsonPath("$.options[1].price.total").value(1088.0))
                .andExpect(jsonPath("$.options[2].stay.name").value("Istanbul Center"))
                .andExpect(jsonPath("$.options[2].price.total").value(1134.9))
                .andExpect(jsonPath("$.options[0].inbound.arrival").value("2027-06-18T02:55:00"));
    }
}
