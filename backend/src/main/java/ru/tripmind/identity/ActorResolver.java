package ru.tripmind.identity;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.util.WebUtils;
import ru.tripmind.web.ApiProblemException;

import java.util.Optional;
import java.util.UUID;

@Component
public class ActorResolver {
    private static final String GUEST_BINDING = ActorResolver.class.getName() + ".guestBinding";

    /** Чтение не создаёт сессию или маркер для неизвестного гостя. */
    public Optional<TripActor> current(HttpServletRequest request) {
        var account = account();
        if (account.isPresent()) {
            return Optional.of(account.get());
        }
        return guestSessionId(request).map(TripActor.Guest::new);
    }

    /** Для обращения к существующему ресурсу: отсутствие привязки не раскрывает его существование. */
    public TripActor requireActor(HttpServletRequest request) {
        return current(request).orElseThrow(ApiProblemException::notFound);
    }

    /** Только для нового ресурса после CSRF-проверки; впервые выделяет гостю маркер. */
    public TripActor forCreate(HttpServletRequest request) {
        var account = account();
        if (account.isPresent()) {
            return account.get();
        }
        var session = request.getSession(true);
        synchronized (WebUtils.getSessionMutex(session)) {
            if (!sameSession(request, session)) {
                throw ApiProblemException.notFound();
            }
            if (session.getAttribute(GUEST_BINDING) instanceof UUID existing) {
                return new TripActor.Guest(existing);
            }
            UUID binding = UUID.randomUUID();
            session.setAttribute(GUEST_BINDING, binding);
            return new TripActor.Guest(binding);
        }
    }

    /** T10 забирает этот маркер из исходной гостевой сессии до успешного входа. */
    public Optional<UUID> guestSessionId(HttpServletRequest request) {
        if (account().isPresent()) {
            return Optional.empty();
        }
        var session = request.getSession(false);
        return session != null && sameSession(request, session)
                && session.getAttribute(GUEST_BINDING) instanceof UUID binding
                ? Optional.of(binding) : Optional.empty();
    }

    void forgetGuest(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(GUEST_BINDING);
        }
    }

    private static boolean sameSession(HttpServletRequest request, jakarta.servlet.http.HttpSession session) {
        String presented = request.getRequestedSessionId();
        return presented == null || presented.equals(session.getId());
    }

    private Optional<TripActor.Account> account() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof AccountPrincipal principal
                ? Optional.of(new TripActor.Account(principal.userId())) : Optional.empty();
    }
}
