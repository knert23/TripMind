package ru.tripmind.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfLogoutHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
class AccountSession {
    private final HttpSessionSecurityContextRepository contextRepository;
    private final ChangeSessionIdAuthenticationStrategy rotateSession = new ChangeSessionIdAuthenticationStrategy();
    private final CsrfAuthenticationStrategy rotateCsrf;
    private final CsrfLogoutHandler removeCsrf;
    private final ActorResolver actors;
    private final SecurityContextLogoutHandler clearSession = new SecurityContextLogoutHandler();

    AccountSession(HttpSessionSecurityContextRepository contextRepository, HttpSessionCsrfTokenRepository tokens,
                   ActorResolver actors) {
        this.contextRepository = contextRepository;
        this.actors = actors;
        this.rotateCsrf = new CsrfAuthenticationStrategy(tokens);
        this.removeCsrf = new CsrfLogoutHandler(tokens);
        this.clearSession.setSecurityContextRepository(contextRepository);
    }

    void signIn(AccountPrincipal account, HttpServletRequest request, HttpServletResponse response) {
        var authentication = UsernamePasswordAuthenticationToken.authenticated(account, null, List.of());
        rotateSession.onAuthentication(authentication, request, response);
        rotateCsrf.onAuthentication(authentication, request, response);
        actors.forgetGuest(request);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        contextRepository.saveContext(context, request, response);
    }

    void signOut(HttpServletRequest request, HttpServletResponse response) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        removeCsrf.logout(request, response, authentication);
        clearSession.logout(request, response, authentication);
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from("JSESSIONID", "")
                .path("/").httpOnly(true).secure(request.isSecure()).sameSite("Lax").maxAge(0).build().toString());
    }
}
