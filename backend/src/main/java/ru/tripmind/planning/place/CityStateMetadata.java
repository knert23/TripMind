package ru.tripmind.planning.place;

import java.util.Set;

/**
 * Geographic classification of sovereign same-name city-states only.
 * Sources: places/SOURCES.md (official government publications).
 * No airport codes, selectable cities or route facts; all those require independent verification.
 */
public final class CityStateMetadata {
    private static final Set<String> CODES = Set.of("SG", "MC", "VA");
    private CityStateMetadata() {}
    public static boolean isCityState(String isoCode) { return isoCode != null && CODES.contains(isoCode); }
}
