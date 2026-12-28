package ru.tripmind.planning.live;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import ru.tripmind.config.ProviderClients;
import ru.tripmind.integration.frankfurter.FrankfurterExchangeRates;
import ru.tripmind.integration.searchapi.GoogleFlights;
import ru.tripmind.integration.searchapi.SearchApiHotels;
import ru.tripmind.integration.searchapi.SearchApiAirbnb;
import ru.tripmind.planning.money.BudgetPricing;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.port.StayPort;

@Configuration(proxyBeanMethods = false)
@Profile("dev & !demo & !test")
@ConditionalOnProperty(prefix = "tripmind.providers", name = "mode", havingValue = "live")
class LivePlanningConfiguration {
    @Bean(name = "tripMindProviderLookups", destroyMethod = "shutdownNow")
    ExecutorService providerLookups() {
        return new ThreadPoolExecutor(8, 8, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32),
                Thread.ofPlatform().name("tripmind-provider-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean
    LivePlanningService livePlanning(PlaceDirectory places, ProviderClients clients, SearchApiHotels hotels,
                                     SearchApiAirbnb apartments, @Qualifier("tripMindProviderLookups") ExecutorService workers,
                                     @Value("${tripmind.providers.search-timeout-ms:250000}") long searchTimeout,
                                     @Value("${tripmind.providers.max-outbound-calls:2}") int maxDepartures,
                                     @Value("${tripmind.providers.max-retries:1}") int retries) {
        Clock clock = Clock.systemUTC();
        var rates = new ReferenceRateCache(new FrankfurterExchangeRates(clients.frankfurter()), clock,
                Duration.ofMinutes(5), 128);
        return new LivePlanningService(places, new GoogleFlights(clients.searchApi(), places, maxDepartures),
                Map.of(StayPort.Type.HOTEL, hotels, StayPort.Type.APARTMENT, apartments), new BudgetPricing(rates), clock,
                workers, Duration.ofMillis(searchTimeout), retries);
    }
}
