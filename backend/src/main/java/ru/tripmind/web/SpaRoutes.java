package ru.tripmind.web;

import org.springframework.boot.autoconfigure.condition.ConditionalOnResource;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** Маршруты браузера, а не общий fallback для API и статических файлов. */
@Controller
@ConditionalOnResource(resources = "classpath:tripmind-spa.marker")
class SpaRoutes {
    private static final String UUID_PATTERN = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

    @GetMapping({"/login", "/profile", "/results", "/results/{searchId:" + UUID_PATTERN + "}",
            "/walk", "/walk/{searchId:" + UUID_PATTERN + "}",
            "/walk/{searchId:" + UUID_PATTERN + "}/{optionId:" + UUID_PATTERN + "}"})
    String index() {
        return "forward:/index.html";
    }
}
