package ru.tripmind.identity;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ProfileController {
    @GetMapping("/api/v1/me")
    ResponseEntity<?> me(@AuthenticationPrincipal AccountPrincipal account, HttpServletRequest request) {
        var csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        // Чтение отложенного токена создаёт гостевую сессию только при необходимости.
        String token = csrf.getToken();
        var reply = ResponseEntity.status(account == null ? HttpStatus.UNAUTHORIZED : HttpStatus.OK);
        return reply.cacheControl(CacheControl.noStore()).header(SecurityConfiguration.CSRF_HEADER, token)
                .body(account == null ? SecurityConfiguration.AUTH_REQUIRED : ProfileResponse.from(account));
    }
}
