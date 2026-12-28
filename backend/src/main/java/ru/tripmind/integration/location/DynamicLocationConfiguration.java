package ru.tripmind.integration.location;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import ru.tripmind.config.ProviderClients;
import ru.tripmind.integration.geoapify.GeoapifyHttp;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods=false)
@Profile("!demo & !test")
@ConditionalOnProperty(prefix="tripmind.providers",name="mode",havingValue="live")
public class DynamicLocationConfiguration {
    @Bean
    @ConditionalOnProperty(name="TRIPMIND_DYNAMIC_PLACES",havingValue="true")
    DynamicLocationResolver dynamicLocationResolver(PlaceDirectory directory, ProviderClients clients,
                                                     Environment env, JsonMapper mapper) {
        boolean patient = env.getProperty("TRIPMIND_DYNAMIC_PLACES_PATIENT", Boolean.class, false);
        var geo = new GeoapifyHttp(env.getProperty("GEOAPIFY_API_KEY"), mapper, patient);
        return new DynamicLocationResolver(directory, geo::get, clients.searchApi()::get, patient);
    }
}
