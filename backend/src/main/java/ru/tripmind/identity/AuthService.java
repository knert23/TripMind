package ru.tripmind.identity;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.tripmind.persistence.UserAccount;
import ru.tripmind.persistence.UserAccountRepository;
import ru.tripmind.web.ApiProblem;
import ru.tripmind.web.ApiProblemException;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

@Service
@Profile({"dev", "test"})
public class AuthService {
    private final UserAccountRepository users;
    private final PasswordEncoder encoder;
    private final GuestTransfer transfer;
    private final String absentAccountHash;

    public AuthService(UserAccountRepository users, PasswordEncoder encoder, GuestTransfer transfer) {
        this.users = users;
        this.encoder = encoder;
        this.transfer = transfer;
        this.absentAccountHash = encoder.encode(UUID.randomUUID().toString());
    }

    @Transactional
    public Authenticated register(AuthRequest input, UUID originalGuestBinding) {
        var pendingTransfer = transfer.lockRequested(input.guestConversationId(), originalGuestBinding);
        String email = input.email().toLowerCase(Locale.ROOT);
        if (users.existsByEmailIgnoreCase(email)) {
            throw duplicateEmail();
        }
        String passwordHash = encoder.encode(input.password());
        try {
            // Сбрасываем вставку здесь: параллельные регистрации контролирует уникальность в PostgreSQL.
            UserAccount saved = users.saveAndFlush(new UserAccount(email, passwordHash, Instant.now()));
            UUID transferred = transfer.adopt(pendingTransfer, saved);
            return new Authenticated(new AccountPrincipal(saved.getId(), saved.getEmail()), transferred);
        } catch (DataIntegrityViolationException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof ConstraintViolationException constraint
                        && "users_email_ci_uq".equals(constraint.getConstraintName())) {
                    throw duplicateEmail();
                }
            }
            throw failure;
        }
    }

    @Transactional
    public Authenticated login(AuthRequest input, UUID originalGuestBinding) {
        UserAccount user = users.findByEmailIgnoreCase(input.email().toLowerCase(Locale.ROOT)).orElse(null);
        boolean passwordMatches = encoder.matches(input.password(),
                user == null ? absentAccountHash : user.getPasswordHash());
        if (!passwordMatches || user == null) {
            throw new ApiProblemException(HttpStatus.UNAUTHORIZED,
                    new ApiProblem(ApiProblem.Code.INVALID_CREDENTIALS, "Неверный email или пароль."));
        }
        UUID transferred = transfer.adopt(transfer.lockRequested(input.guestConversationId(), originalGuestBinding),
                user);
        return new Authenticated(new AccountPrincipal(user.getId(), user.getEmail()), transferred);
    }

    record Authenticated(AccountPrincipal account, UUID transferredConversationId) {
    }

    private static ApiProblemException duplicateEmail() {
        return new ApiProblemException(HttpStatus.CONFLICT,
                new ApiProblem(ApiProblem.Code.DUPLICATE_EMAIL, "Аккаунт с таким email уже существует."));
    }
}
