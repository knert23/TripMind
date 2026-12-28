package ru.tripmind.integration.searchapi;

import org.slf4j.LoggerFactory;

/** Optional aggregate diagnostics: numeric counts and fixed phases only. */
public final class AirbnbDiagnostics {
    private static final boolean ENABLED = "true".equals(System.getenv("TRIPMIND_AIRBNB_DIAGNOSTICS"));

    private AirbnbDiagnostics() {}

    public static boolean enabled() { return ENABLED; }

    public static void response(int rows, int mapped, long taxed) {
        if (ENABLED) LoggerFactory.getLogger(AirbnbDiagnostics.class)
                .info("AIRBNB_DIAG_RESPONSE rows={} mapped={} taxed={}", rows, mapped, taxed);
    }

    public static void rejected(int rows) {
        if (ENABLED) LoggerFactory.getLogger(AirbnbDiagnostics.class)
                .info("AIRBNB_DIAG_REJECTED rows={}", rows);
    }

    public static void ranking(long candidates, long top) {
        if (ENABLED) LoggerFactory.getLogger(AirbnbDiagnostics.class)
                .info("AIRBNB_DIAG_RANK candidates={} top={}", candidates, top);
    }
}
