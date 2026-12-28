package ru.tripmind.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import ru.tripmind.web.ApiProblem;
import ru.tripmind.web.ApiProblemException;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ActorResolverTest {
    private final ActorResolver actors = new ActorResolver();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void resolvesOnlyServerSideSessionAndTrustedPrincipal() {
        var aliceRequest = new MockHttpServletRequest();
        assertTrue(actors.current(aliceRequest).isEmpty());
        assertNull(aliceRequest.getSession(false));
        assertEquals(ApiProblem.Code.NOT_FOUND,
                assertThrows(ApiProblemException.class, () -> actors.requireActor(aliceRequest)).getProblem().code());

        var aliceGuest = assertInstanceOf(TripActor.Guest.class, actors.forCreate(aliceRequest));
        assertNotEquals(aliceGuest.guestSessionId().toString(), aliceRequest.getSession().getId());
        assertEquals(aliceGuest, actors.requireActor(aliceRequest));
        assertEquals(aliceGuest.guestSessionId(), actors.guestSessionId(aliceRequest).orElseThrow());

        var bobRequest = new MockHttpServletRequest();
        String forgedActor = aliceGuest.guestSessionId().toString();
        bobRequest.setParameter("guestSessionId", forgedActor);
        bobRequest.addHeader("X-Guest-Session", forgedActor);
        bobRequest.setContentType("application/json");
        bobRequest.setContent(("{\"user_id\":\"" + forgedActor + "\"}").getBytes(StandardCharsets.UTF_8));
        assertTrue(actors.current(bobRequest).isEmpty());
        assertNotEquals(aliceGuest, actors.forCreate(bobRequest));

        var sessions = new AccountSession(new HttpSessionSecurityContextRepository(),
                new HttpSessionCsrfTokenRepository(), actors);
        UUID aliceAccount = UUID.randomUUID();
        sessions.signIn(new AccountPrincipal(aliceAccount, "alice@example.test"), aliceRequest,
                new MockHttpServletResponse());
        assertEquals(new TripActor.Account(aliceAccount), actors.requireActor(aliceRequest));
        assertEquals(new TripActor.Account(aliceAccount), actors.forCreate(aliceRequest));
        assertTrue(actors.guestSessionId(aliceRequest).isEmpty());
        // Проверяем удаление старой привязки, а не только её сокрытие при активном аккаунте.
        SecurityContextHolder.clearContext();
        assertTrue(actors.guestSessionId(aliceRequest).isEmpty());
        assertNotEquals(aliceGuest, actors.forCreate(aliceRequest));
    }
}
