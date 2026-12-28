package ru.tripmind.identity;

import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.JsonNode;

import java.util.Set;
import java.util.UUID;

record AuthRequest(@NotBlank @Email @Size(max = 254) String email, String password, UUID guestConversationId) {
    private static final Set<String> FIELDS = Set.of("email", "password", "guestConversationId");

    static AuthRequest parse(JsonNode body, Validator validator, int minimumPasswordLength) {
        if (body == null || !body.isObject()) {
            throw ApiProblemException.validation("body", "INVALID_TYPE", "Ожидается JSON-объект.");
        }
        for (String field : body.propertyNames()) {
            if (!FIELDS.contains(field)) {
                // Имя поля тоже не отражаем: произвольный клиентский JSON не является безопасным журналом.
                throw ApiProblemException.validation("body", "UNKNOWN_FIELD", "В запросе есть неизвестное поле.");
            }
        }
        String email = stringField(body, "email");
        if (!validator.validateValue(AuthRequest.class, "email", email).isEmpty()) {
            throw ApiProblemException.validation("email", "INVALID_EMAIL", "Укажите корректный email.");
        }
        String password = stringField(body, "password");
        int characters = password.codePointCount(0, password.length());
        if (characters < minimumPasswordLength || characters > 128) {
            throw ApiProblemException.validation("password", "INVALID_LENGTH",
                    "Длина пароля должна быть от " + minimumPasswordLength + " до 128 символов.");
        }
        UUID guest = null;
        if (body.has("guestConversationId")) {
            String value = stringField(body, "guestConversationId");
            try {
                guest = UUID.fromString(value);
                if (!guest.toString().equalsIgnoreCase(value)) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException ignored) {
                throw ApiProblemException.validation("guestConversationId", "INVALID_UUID",
                        "Укажите корректный идентификатор диалога.");
            }
        }
        return new AuthRequest(email, password, guest);
    }

    private static String stringField(JsonNode body, String name) {
        JsonNode node = body.get(name);
        if (node == null || !node.isString()) {
            throw ApiProblemException.validation(name, "INVALID_TYPE", "Ожидается строка.");
        }
        return node.stringValue();
    }

    @Override
    public String toString() {
        return "AuthRequest[credentials redacted]";
    }
}
