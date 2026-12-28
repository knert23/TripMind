package ru.tripmind.trips;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.tripmind.identity.ActorResolver;
import ru.tripmind.web.ApiProblemException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/trips")
@Profile({"dev", "test"})
class TripController {
    private final ActorResolver actors;
    private final TripService service;
    private final JsonMapper input;

    TripController(ActorResolver actors, TripService service, JsonMapper mapper) {
        this.actors = actors;
        this.service = service;
        this.input = mapper.rebuild().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<TripProjection.View> save(HttpServletRequest request, @RequestBody String body) {
        JsonNode payload;
        try {
            payload = input.readTree(body);
        } catch (JacksonException invalidJson) {
            throw ApiProblemException.validation("body", "INVALID_JSON", "Неверный JSON запроса.");
        }
        var result = service.save(actors.requireActor(request), TripRequest.parse(payload));
        if (result.created()) {
            return ResponseEntity.created(URI.create("/api/v1/trips/" + result.view().id()))
                    .cacheControl(CacheControl.noStore()).body(result.view());
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result.view());
    }

    @GetMapping
    ResponseEntity<List<TripProjection.View>> list(HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.list(actors.requireActor(request)));
    }

    @GetMapping("/{id}")
    ResponseEntity<TripProjection.View> get(@PathVariable String id, HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.get(actors.requireActor(request), resource(id)));
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> delete(@PathVariable String id, HttpServletRequest request) {
        service.delete(actors.requireActor(request), resource(id));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static UUID resource(String value) {
        UUID id = TripRequest.parseId(value);
        if (id == null) {
            throw ApiProblemException.notFound();
        }
        return id;
    }
}
