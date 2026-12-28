package ru.tripmind.demo;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DemoController {
    private final DemoCatalog catalog;

    public DemoController(DemoCatalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/api/v1/demo/options")
    public DemoCatalog.Example options() {
        return catalog.options();
    }
}
