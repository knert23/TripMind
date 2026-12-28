package ru.tripmind.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.web.util.HttpSessionMutexListener;
import ru.tripmind.web.ApiProblem;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.function.Supplier;

@Configuration(proxyBeanMethods = false)
public class SecurityConfiguration {
    public static final String CSRF_HEADER = "X-CSRF-Token";
    static final ApiProblem AUTH_REQUIRED = new ApiProblem(ApiProblem.Code.AUTH_REQUIRED, "Войдите в аккаунт.");
    private static final ApiProblem INVALID_CSRF =
            new ApiProblem(ApiProblem.Code.INVALID_CSRF, "Обновите токен запроса.");

    @Bean
    HttpSessionMutexListener sessionMutexListener() {
        return new HttpSessionMutexListener();
    }

    @Bean
    HttpSessionCsrfTokenRepository csrfTokens() {
        var tokens = new HttpSessionCsrfTokenRepository();
        tokens.setHeaderName(CSRF_HEADER);
        return tokens;
    }

    @Bean
    HttpSessionSecurityContextRepository sessionContext() {
        var repository = new HttpSessionSecurityContextRepository();
        repository.setDisableUrlRewriting(true);
        return repository;
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, HttpSessionCsrfTokenRepository tokens,
                                            HttpSessionSecurityContextRepository sessionContext,
                                            JsonMapper mapper) {
        var tokenHandler = new XorCsrfTokenRequestAttributeHandler();
        return http
                .securityContext(context -> context.securityContextRepository(sessionContext))
                .requestCache(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .csrf(csrf -> csrf.csrfTokenRepository(tokens).csrfTokenRequestHandler(new CsrfTokenRequestHandler() {
                    @Override
                    public void handle(HttpServletRequest request, HttpServletResponse response,
                                       Supplier<CsrfToken> deferredToken) {
                        tokenHandler.handle(request, response, deferredToken);
                    }

                    @Override
                    public String resolveCsrfTokenValue(HttpServletRequest request, CsrfToken token) {
                        // Для REST принимаем токен только из заголовка, не из параметров URL/формы.
                        return request.getHeader(CSRF_HEADER) == null
                                ? null : tokenHandler.resolveCsrfTokenValue(request, token);
                    }
                }))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, exception) ->
                                writeProblem(response, mapper, HttpStatus.UNAUTHORIZED, AUTH_REQUIRED))
                        .accessDeniedHandler((request, response, exception) ->
                                writeProblem(response, mapper, HttpStatus.FORBIDDEN, INVALID_CSRF)))
                .authorizeHttpRequests(access -> access
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/logout").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/v1/conversations").authenticated()
                        .requestMatchers("/api/v1/trips", "/api/v1/trips/**").authenticated()
                        .anyRequest().permitAll())
                .build();
    }

    private static void writeProblem(HttpServletResponse response, JsonMapper mapper, HttpStatus status,
                                     ApiProblem problem) throws IOException {
        response.setStatus(status.value());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(), problem);
    }
}
