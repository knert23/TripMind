package ru.tripmind.agent.tools;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.tripmind.demo.DemoCatalog;
import ru.tripmind.integration.searchapi.StayMapper;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class AgentOrchestratorTest {
    final JsonMapper json=JsonMapper.builder().build();
    final JsonNode draft=json.readTree("""
        {"originCityId":"RU:MOW","destinationCityId":"TR:IST","outboundDate":"2027-06-10",
         "returnDate":"2027-06-17","adults":2,"budget":{"amount":150000,"currency":"RUB"}}
        """);
    AgentOrchestrator agent() throws Exception {
        var stock=new TravelInventory(null,new DemoCatalog(new StayMapper(),json),new PlaceDirectory(json),json,"fixture");
        return new AgentOrchestrator(stock,null,json);
    }

    @Test void parallelSearchRespectsStayTypeAndReturnsFactsToModel() throws Exception {
        var agent=agent();
        var id=UUID.randomUUID();
        var steps=new AtomicInteger();
        for(int turn=0;turn<2;turn++) {
            var result=agent.run(id,draft,"Найди билеты и отели",json.createArrayNode(),json.createArrayNode(),
                    (messages,functions)->{
                        assertFalse(functions.toString().contains("search_apartments"));
                        if(steps.getAndIncrement()%2==0) return json.readTree("""
                            {"role":"assistant","functions_state_id":"state","function_call":{"name":"search_trip","arguments":{}}}
                            """);
                        assertEquals("state",messages.path(messages.size()-2).path("functions_state_id").asString());
                        var message=messages.path(messages.size()-1);
                        assertEquals("function",message.path("role").asString());
                        assertTrue(message.path("content").asString().contains("compare_options"));
                        return json.readTree("{\"content\":\"Сравните время вылета.\"}");
                    },s->{});
            assertFalse(result.has("search_apartments"));
            assertEquals(turn==1,result.path("search_flights").has("cached"));
            assertFalse(result.path("compare_options").path("rows").isEmpty());
        }
        assertEquals(4,steps.get());
    }

    @Test void unexpectedArgumentsAndDuplicateCallsAreRejected() throws Exception {
        var agent=agent();
        var allowed=ToolRegistry.available(draft,false);
        assertThrows(IllegalArgumentException.class,()->ToolRegistry.validate("search_hotels",draft,allowed));
        assertThrows(IllegalArgumentException.class,()->ToolRegistry.validate("book",json.createObjectNode(),allowed));
        var calls=new AtomicInteger();
        var result=agent.run(UUID.randomUUID(),draft,"Только билеты",json.createArrayNode(),json.createArrayNode(),
                (messages,functions)->{
                    calls.incrementAndGet();
                    return json.readTree("{\"function_call\":{\"name\":\"search_flights\",\"arguments\":{}}}");
                },s->{});
        assertEquals(2,calls.get());
        assertTrue(result.has("notice"));
        assertTrue(result.has("search_flights"));
    }
}
