package ru.tripmind.planning.search;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.planning.live.LivePlanningService;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LiveSearchModeTest {
    @Test
    void defaultDevDemoAndAllTestModesNeverResolveLiveProviders() {
        var fixture = mock(FixtureSearch.class);
        var criteria = mock(SearchInput.Criteria.class);
        @SuppressWarnings("unchecked")
        var providers = (ObjectProvider<LivePlanningService>) mock(ObjectProvider.class);
        var expected = new FixtureSearch.Result(SearchJob.Status.COMPLETED, List.of(), null, List.of());
        when(fixture.execute(criteria)).thenReturn(expected);
        var mapper = JsonMapper.builder().build();
        var standard = new MockEnvironment();
        standard.setActiveProfiles("dev");
        assertSame(expected, LiveSearchResult.execute(criteria, standard, fixture, providers, mapper));
        for (String profile : List.of("demo", "test")) {
            var environment = new MockEnvironment().withProperty("tripmind.providers.mode", "live");
            environment.setActiveProfiles("dev", profile);
            assertSame(expected, LiveSearchResult.execute(criteria, environment, fixture, providers, mapper));
            environment.setActiveProfiles(profile);
            assertSame(expected, LiveSearchResult.execute(criteria, environment, fixture, providers, mapper));
        }
        verifyNoInteractions(providers);
        verify(fixture, times(5)).execute(criteria);
    }

    @Test
    void explicitlyLiveWithoutReadyAdapterNeverFallsBackToDemoPrices() {
        var fixture = mock(FixtureSearch.class);
        @SuppressWarnings("unchecked")
        var providers = (ObjectProvider<LivePlanningService>) mock(ObjectProvider.class);
        var env = new MockEnvironment().withProperty("tripmind.providers.mode", "live");
        env.setActiveProfiles("dev");
        var result = LiveSearchResult.execute(mock(SearchInput.Criteria.class), env, fixture, providers,
                JsonMapper.builder().build());
        assertEquals(SearchJob.Status.FAILED, result.status());
        assertTrue(result.options().isEmpty());
        assertEquals("LIVE_PROVIDERS_UNAVAILABLE", result.warnings().getFirst().code());
        verify(providers).getIfAvailable();
        verifyNoInteractions(fixture);
    }
}
