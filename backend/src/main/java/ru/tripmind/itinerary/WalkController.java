package ru.tripmind.itinerary;

import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.tripmind.identity.ActorResolver;
import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.JsonNode;

@RestController
@Profile({"dev", "test"})
class WalkController {
    private final ActorResolver actors;
    private final WalkService service;

    WalkController(ActorResolver actors, WalkService service) {
        this.actors = actors;
        this.service = service;
    }

    @PostMapping("/api/v1/searches/{searchId}/options/{optionId}/walks")
    ResponseEntity<JsonNode> open(HttpServletRequest request, @PathVariable String searchId,
                                  @PathVariable String optionId) {
        var result = service.createOrRead(actors.requireActor(request), id(searchId), id(optionId));
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .cacheControl(CacheControl.noStore()).body(result.view());
    }

    private static UUID id(String value) {
        try {
            var id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // Угаданный и неверный идентификаторы снаружи не различаются.
        }
        throw ApiProblemException.notFound();
    }
}
