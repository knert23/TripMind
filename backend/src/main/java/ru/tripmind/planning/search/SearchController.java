package ru.tripmind.planning.search;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.tripmind.identity.ActorResolver;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.web.ApiProblemException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/searches")
@Profile({"dev", "test"})
class SearchController {
    private final ActorResolver actors;
    private final SearchService service;
    private final JsonMapper inboundMapper;
    private final PlaceDirectory places;

    SearchController(ActorResolver actors, SearchService service, JsonMapper mapper, PlaceDirectory places) {
        this.places = places;
        this.actors = actors;
        this.service = service;
        this.inboundMapper = mapper.rebuild().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<SearchService.Accepted> start(@RequestBody String body,
                                                 @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                                 HttpServletRequest request) {
        JsonNode node;
        try {
            node = inboundMapper.readTree(body);
        } catch (JacksonException invalidJson) {
            throw SearchInput.bad("body", "INVALID_JSON", "Неверный JSON запроса.");
        }
        SearchInput input = SearchInput.parse(node);
        UUID command = SearchInput.uuid(key, "Idempotency-Key");
        if (input.criteria() != null) {
            var criteria = input.criteria();
            if (places.find(criteria.origin()).isEmpty()) {
                throw SearchInput.bad("criteria.originCityId", "UNKNOWN_CITY", "Уточните город отправления.");
            }
            if (places.find(criteria.destination()).isEmpty()) {
                throw SearchInput.bad("criteria.destinationCityId", "UNKNOWN_CITY", "Уточните город назначения.");
            }
        }
        var accepted = input.refreshTrip() != null
                ? service.refresh(actors.current(request).orElse(null), command, input)
                : service.start(actors.requireActor(request), command, input);
        return ResponseEntity.accepted().location(URI.create(accepted.statusUrl()))
                .cacheControl(CacheControl.noStore()).body(accepted);
    }

    @GetMapping("/{id}")
    ResponseEntity<JsonNode> status(@PathVariable String id, HttpServletRequest request) {
        UUID search;
        try {
            search = SearchInput.uuid(id, "id");
        } catch (ApiProblemException invalid) {
            throw ApiProblemException.notFound();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.status(actors.requireActor(request), search));
    }
}
