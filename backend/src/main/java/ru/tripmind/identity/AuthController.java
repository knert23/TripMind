package ru.tripmind.identity;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Validator;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.WebUtils;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/auth")
@Profile({"dev", "test"})
class AuthController {
    private final AuthService service;
    private final AccountSession sessions;
    private final ActorResolver actors;
    private final Validator validator;

    AuthController(AuthService service, AccountSession sessions, ActorResolver actors, Validator validator) {
        this.service = service;
        this.sessions = sessions;
        this.actors = actors;
        this.validator = validator;
    }

    @PostMapping(value = "/register", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<AuthResponse> register(@RequestBody JsonNode body, HttpServletRequest request,
                                          HttpServletResponse response) {
        return authenticate(AuthRequest.parse(body, validator, 8), true, request, response);
    }

    @PostMapping(value = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<AuthResponse> login(@RequestBody JsonNode body, HttpServletRequest request,
                                       HttpServletResponse response) {
        return authenticate(AuthRequest.parse(body, validator, 1), false, request, response);
    }

    private ResponseEntity<AuthResponse> authenticate(AuthRequest input, boolean registration,
                                                       HttpServletRequest request, HttpServletResponse response) {
        var session = request.getSession(false);
        if (session == null) {
            return complete(input, registration, request, response);
        }
        synchronized (WebUtils.getSessionMutex(session)) {
            // Два параллельных входа со старым cookie не могут перенести разные разговоры
            // до того, как первый сменит сессию и погасит гостевую привязку.
            return complete(input, registration, request, response);
        }
    }

    private ResponseEntity<AuthResponse> complete(AuthRequest input, boolean registration,
                                                   HttpServletRequest request, HttpServletResponse response) {
        UUID originalGuestBinding = actors.guestSessionId(request).orElse(null);
        AuthService.Authenticated result = registration ? service.register(input, originalGuestBinding)
                : service.login(input, originalGuestBinding);
        // Сервис уже зафиксировал транзакцию, либо выбросил ошибку без изменения сессии.
        sessions.signIn(result.account(), request, response);
        return ResponseEntity.status(registration ? HttpStatus.CREATED : HttpStatus.OK)
                .cacheControl(CacheControl.noStore())
                .body(new AuthResponse(ProfileResponse.from(result.account()), result.transferredConversationId()));
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        sessions.signOut(request, response);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthResponse(ProfileResponse profile, UUID transferredConversationId) {
    }
}
