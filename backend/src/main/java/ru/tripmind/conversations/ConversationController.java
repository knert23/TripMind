package ru.tripmind.conversations;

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
import ru.tripmind.web.ApiProblemException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/conversations")
@Profile({"dev", "test"})
class ConversationController {
    private final ActorResolver actors;
    private final ConversationService service;
    private final ConversationAgentPreflight agentPreflight;
    private final JsonMapper requestMapper;

    ConversationController(ActorResolver actors, ConversationService service,
                           ConversationAgentPreflight agentPreflight, JsonMapper mapper) {
        this.actors = actors;
        this.service = service;
        this.agentPreflight = agentPreflight;
        this.requestMapper = mapper.rebuild().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build();
    }

    @PostMapping
    ResponseEntity<ConversationService.Summary> create(HttpServletRequest request) {
        var summary = service.create(actors.forCreate(request));
        return ResponseEntity.created(URI.create("/api/v1/conversations/" + summary.id()))
                .cacheControl(CacheControl.noStore()).body(summary);
    }

    @GetMapping
    ResponseEntity<List<ConversationService.Summary>> list(HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.list(actors.requireActor(request)));
    }

    @GetMapping("/{id}")
    ResponseEntity<ConversationService.Detail> get(@PathVariable String id, HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.get(actors.requireActor(request), resourceId(id)));
    }

    @PostMapping(path = "/{id}/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<JsonNode> post(@PathVariable String id, HttpServletRequest request,
                                  @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                  @RequestBody String body) {
        var actor = actors.requireActor(request);
        UUID resource = resourceId(id);
        UUID operation = MessageInput.uuid(key, "Idempotency-Key");
        JsonNode decoded;
        try {
            decoded = requestMapper.readTree(body);
        } catch (JacksonException invalidJson) {
            throw ApiProblemException.validation("body", "INVALID_JSON", "Неверный JSON запроса.");
        }
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore())
                .body(agentPreflight.post(actor, resource, operation, MessageInput.parse(decoded)));
    }

    private static UUID resourceId(String id) {
        try {
            return MessageInput.uuid(id, "id");
        } catch (ApiProblemException invalid) {
            throw ApiProblemException.notFound();
        }
    }
}
