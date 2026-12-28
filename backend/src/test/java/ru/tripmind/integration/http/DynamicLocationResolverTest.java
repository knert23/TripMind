package ru.tripmind.integration.http;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.tripmind.integration.location.DynamicLocationResolver;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class DynamicLocationResolverTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static JsonNode read(String text) { return JSON.readTree(text); }
    private static final String COUNTRY = """
        {"results":[{"result_type":"country","country":"Израиль","country_code":"il","rank":{"confidence":1}}]}
        """;
    private static final String CITY = """
        {"results":[{"result_type":"city","city":"Тель-Авив","country":"Израиль","country_code":"il",
        "lon":34.78,"lat":32.08,"timezone":{"name":"Asia/Jerusalem"},"rank":{"confidence":0.98}}]}
        """;
    private static final String AIRPORTS = """
        {"locations":[{"type":"city","short_name":"Тель-Авив","full_name":"Тель-Авив, Израиль",
        "airports":[{"type":"airport","airport_code":"TLV"},{"type":"airport","airport_code":"<bad>"}]}]}
        """;

    @Test
    void countryDoesNotCallSearchAndCityUsesExactlyOneCappedLookup() throws Exception {
        var directory = new PlaceDirectory(JSON);
        var geo = new AtomicInteger();
        var hits = new AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/search", e -> {
            hits.incrementAndGet();
            assertTrue(e.getRequestURI().getQuery().contains("google_flights_location_search"));
            assertTrue(e.getRequestURI().getQuery().contains("search_type=arrival"));
            var data=AIRPORTS.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            e.sendResponseHeaders(200,data.length);try(var out=e.getResponseBody()){out.write(data);}
        });
        server.start();
        try {
            var http=new ProviderHttp(ProviderHttp.Source.SEARCH_API,URI.create("http://127.0.0.1:"+server.getAddress().getPort()),
                    null,Duration.ofSeconds(1),Duration.ofSeconds(1),4096,JSON,Clock.systemUTC(),true,SearchApiProcessCap.from("1"));
            var resolver=new DynamicLocationResolver(directory,(p,q)->{
                geo.incrementAndGet(); assertEquals(List.of("v1","geocode","search"),p);
                return read(q.get("text").equals("Израиль")?COUNTRY:CITY);
            },http::get);
            var country=resolver.resolve("Израиль",false);
            assertNotNull(country); assertEquals("IL",country.countryCode()); assertTrue(country.cities().isEmpty());
            assertEquals(0,hits.get()); assertEquals("IL",directory.countryCode("Израиль").orElseThrow());
            var city=resolver.resolve("Тель-Авив",false);
            assertNotNull(city); assertEquals(List.of("TLV"),city.cities().getFirst().airportCodes());
            assertEquals("IL:TLV",directory.findByAirport("TLV").orElseThrow().id());
            assertNull(resolver.resolve("Тель-Авив",false)); // process cap exhausted; no second HTTP call
            assertEquals(2,geo.get()); assertEquals(1,hits.get());
        } finally { server.stop(0); }
    }

    @Test
    void isoCountriesAndUniqueRussianInflectionsNeedNoProviderAndNeverChooseCity() throws Exception {
        var directory=new PlaceDirectory(JSON);
        var resolver=new DynamicLocationResolver(directory,(p,q)->{fail("no country geocode");return null;},
                (p,q)->{fail("no country airport lookup");return null;});
        var tests=Map.of("Германию","DE","Германии","DE","Germany","DE","Францию","FR",
                "Японию","JP","Японии","JP","Израиля","IL","Вьетнамом","VN");
        for(var entry:tests.entrySet()) {
            var result=resolver.resolve(entry.getKey(),false);
            assertNotNull(result,entry.getKey());
            assertEquals(entry.getValue(),result.countryCode());
            assertTrue(result.cities().isEmpty());
            assertEquals(entry.getValue(),directory.countryCode(entry.getKey()).orElseThrow());
        }
        assertEquals("Германия",DynamicLocationResolver.canonicalCountry("Германию").orElseThrow());
        assertTrue(DynamicLocationResolver.countryCodeForHint("Берлин").isEmpty());
        assertTrue(DynamicLocationResolver.countryCodeForHint("Германия Берлин").isEmpty());
    }

    @Test
    void cldrCountryShortNamesAndDottedInitialsNeedNoProvider() throws Exception {
        var directory = new PlaceDirectory(JSON);
        var resolver = new DynamicLocationResolver(directory,(p,q)->{fail("no geocode for known country");return null;},
                (p,q)->{fail("no airport lookup for country");return null;});
        var aliases=Map.ofEntries(Map.entry("сша","US"),Map.entry("США.","US"),Map.entry("С.Ш.А.","US"),Map.entry("U.S.A.","US"),
                Map.entry("USA","US"),Map.entry("UK","GB"),Map.entry("U. K.","GB"),Map.entry("GBR","GB"),
                Map.entry("Британию","GB"),Map.entry("ОАЭ","AE"),Map.entry("U.A.E.","AE"),Map.entry("ARE","AE"),
                Map.entry("ЮАР","ZA"),Map.entry("КНДР","KP"));
        for(var entry:aliases.entrySet()){
            assertEquals(entry.getValue(),DynamicLocationResolver.countryCodeForHint(entry.getKey()).orElseThrow());
            var result=resolver.resolve(entry.getKey(),false);
            assertNotNull(result, entry.getKey()); assertEquals(entry.getValue(),result.countryCode());
            assertTrue(result.cities().isEmpty()); assertEquals(entry.getValue(),directory.countryCode(entry.getKey()).orElseThrow());
        }
        for(var region:List.of("Америка","Америку","Americas","Европа","Африка","Европейский союз","Берлин"))
            assertTrue(DynamicLocationResolver.countryCodeForHint(region).isEmpty(),region);
    }

    @Test
    void sovereignCityStateVerifiesCountryShapeAndAirportCityWithoutReaskingOrRepeating() throws Exception {
        var directory = new PlaceDirectory(JSON);
        var geocodes=new AtomicInteger(); var searches=new AtomicInteger();
        String geo = """
            {"results":[{"result_type":"country","country":"Singapore","country_code":"sg",
             "lon":103.8,"lat":1.35,"timezone":{"name":"Asia/Singapore"},"rank":{"confidence":1}}]}
            """;
        String airportRows = """
            {"locations":[{"type":"city","short_name":"Singapore","full_name":"Singapore",
             "airports":[{"type":"airport","airport_code":"SIN","city":"Singapore"},
                         {"type":"airport","airport_code":"JHB","city":"Johor Bahru"}]}]}
            """;
        var resolver = new DynamicLocationResolver(directory,(p,q)->{
            geocodes.incrementAndGet(); assertEquals("countrycode:sg",q.get("filter")); assertEquals("Сингапур",q.get("text"));
            return read(geo);
        },(p,q)->{
            searches.incrementAndGet(); assertEquals("Singapore, Singapore",q.get("q")); return read(airportRows);
        });
        directory.registerCountry("SG",List.of("Сингапур","Singapore"));
        assertTrue(directory.resolve("Сингапур").directCity().isEmpty());
        var verified = resolver.verify("Сингапур",false);
        assertNotNull(verified.resolution()); assertEquals("SG",verified.resolution().countryCode());
        assertEquals("SG:SIN",verified.resolution().cities().getFirst().id());
        assertEquals(List.of("SIN"),verified.resolution().cities().getFirst().airportCodes());
        assertTrue(directory.findByAirport("JHB").isEmpty());
        assertEquals("SG:SIN",directory.resolve("Сингапур").directCity().orElseThrow().id());
        assertEquals("SG:SIN",directory.resolve("Singapore").directCity().orElseThrow().id());
        assertNotNull(resolver.verify("Singapore",false).resolution()); assertEquals(1,geocodes.get()); assertEquals(1,searches.get());
        assertTrue(DynamicLocationResolver.isCityStateHint("Сингапур"));
        assertTrue(DynamicLocationResolver.isCityStateHint("Монако"));
        assertTrue(DynamicLocationResolver.isCityStateHint("Ватикан"));
        assertFalse(DynamicLocationResolver.isCityStateHint("Люксембург"));
        assertFalse(DynamicLocationResolver.isCityStateHint("Россия"));

        var fresh=new PlaceDirectory(JSON);
        var wrongCountry = new DynamicLocationResolver(fresh,(p,q)->read(geo.replace("\"sg\"","\"my\"")),
                (p,q)->{fail("wrong country must not invoke airport lookup");return null;});
        assertEquals(DynamicLocationResolver.FailureReason.GEO_COUNTRY_MISMATCH,wrongCountry.verify("Сингапур",false).failure());
        var noAirport = new DynamicLocationResolver(fresh,(p,q)->read(geo),
                (p,q)->read(airportRows.replace("\"city\":\"Singapore\"","\"city\":\"Johor Bahru\"")));
        assertEquals(DynamicLocationResolver.FailureReason.SEARCH_MISMATCH,noAirport.verify("Сингапур",false).failure());
        var conflicting = new DynamicLocationResolver(fresh,(p,q)->read(geo),
                (p,q)->read(airportRows.replace("\"full_name\":\"Singapore\"","\"full_name\":\"Singapore, Malaysia\"")));
        assertEquals(DynamicLocationResolver.FailureReason.SEARCH_MISMATCH,conflicting.verify("Сингапур",false).failure());
        var descriptionConflict = new DynamicLocationResolver(fresh,(p,q)->read(geo),
                (p,q)->read(airportRows.replace("\"full_name\":\"Singapore\"","\"description\":\"City in Malaysia\",\"full_name\":\"Singapore\"")));
        assertEquals(DynamicLocationResolver.FailureReason.SEARCH_MISMATCH,descriptionConflict.verify("Сингапур",false).failure());
        assertTrue(fresh.findByAirport("SIN").isEmpty());
        var cityShape = new DynamicLocationResolver(fresh,(p,q)->read(geo.replace("\"result_type\":\"country\"","\"result_type\":\"city\",\"city\":\"Singapore\"")),
                (p,q)->read(airportRows));
        assertNotNull(cityShape.verify("Сингапур",false).resolution());
    }

    @Test
    void fullMatchAcceptsExactUserAliasButRejectsUnverifiedOrConflictingSuggestions() throws Exception {
        String geoAlias = CITY.replace("Тель-Авив","Тель-Авив-Яффо")
                .replace("\"confidence\":0.98","\"confidence\":0.98,\"match_type\":\"full_match\"");
        var directory = new PlaceDirectory(JSON);
        var resolver = new DynamicLocationResolver(directory,(p,q)->read(geoAlias),
                (p,q)->{ assertEquals("Тель-Авив, Израиль",q.get("q")); return read(AIRPORTS); });
        var found = resolver.resolve("Тель-Авив",false);
        assertNotNull(found);
        assertEquals("Тель-Авив-Яффо",found.cities().getFirst().name());
        assertEquals("IL:TLV",directory.resolve("Тель-Авив").directCity().orElseThrow().id());
        var isolated = new PlaceDirectory(JSON);
        var unverified = new DynamicLocationResolver(isolated,(p,q)->read(CITY.replace("Тель-Авив","Тель-Авив-Яффо")),
                (p,q)->read(AIRPORTS));
        assertNull(unverified.resolve("Тель-Авив",false));
        String conflict = AIRPORTS.replace("]}", "]}")
                .replace("\"locations\":[","\"locations\":[{\"type\":\"city\",\"short_name\":\"Тель-Авив-Яффо\",\"full_name\":\"Тель-Авив-Яффо, Израиль\",\"airports\":[{\"type\":\"airport\",\"airport_code\":\"ABC\"}]},");
        var ambiguous = new DynamicLocationResolver(isolated,(p,q)->read(geoAlias),(p,q)->read(conflict));
        assertNull(ambiguous.resolve("Тель-Авив",false));
        assertTrue(isolated.findByAirport("TLV").isEmpty());
    }

    @Test
    void delegatedCityUsesVerifiedCountryFilterAndRejectsForeignMatchesBeforeAirportLookup() throws Exception {
        var directory = new PlaceDirectory(JSON);
        var geocodes = new AtomicInteger(); var airportLookups = new AtomicInteger();
        String mx = CITY.replace("Тель-Авив","Мехико").replace("Израиль","Мексика")
                .replace("\"il\"","\"mx\"").replace("Asia/Jerusalem","America/Mexico_City");
        String mexicoAirports = AIRPORTS.replace("Тель-Авив","Мехико").replace("Израиль","Мексика")
                .replace("TLV","MEX");
        var resolver = new DynamicLocationResolver(directory,(p,q)->{
            geocodes.incrementAndGet();
            assertEquals("countrycode:mx",q.get("filter")); return read(mx);
        },(p,q)->{airportLookups.incrementAndGet(); assertEquals("Мехико, Мексика",q.get("q"));return read(mexicoAirports);});
        var resolved = resolver.resolve("Мехико",false,"MX");
        assertNotNull(resolved); assertEquals("MX", resolved.countryCode());
        assertEquals("MX:MEX",resolved.cities().getFirst().id());
        assertNotNull(resolver.resolve("Мехико",false,"MX"));
        assertEquals(1,geocodes.get()); assertEquals(1,airportLookups.get());

        var fresh = new PlaceDirectory(JSON);
        fresh.registerVerified("DE",List.of("Германия"),"DE:ABC","Мехико",List.of("Мехико"),List.of("ABC"),
                "Europe/Berlin",List.of(10.0,50.0));
        var mismatch = new DynamicLocationResolver(fresh,(p,q)->{
            geocodes.incrementAndGet(); assertEquals("countrycode:mx",q.get("filter"));
            return read(mx.replace("\"mx\"","\"de\"").replace("Мексика","Германия"));
        },(p,q)->{fail("country mismatch must not request airports");return null;});
        assertNull(mismatch.resolve("Мехико",false,"MX"));
        assertTrue(fresh.findByAirport("MEX").isEmpty());
        assertNull(mismatch.resolve("Германия",false,"MX"));
        assertNull(mismatch.resolve("Мехико",false,"bad"));
        assertEquals(2,geocodes.get()); assertEquals(1,airportLookups.get());
    }

    @Test
    void typedFailuresAllowOnlyExplicitRetryAndNeverGuessOrStoreUnverifiedLocation() throws Exception {
        var directory = new PlaceDirectory(JSON);
        var geocodes = new AtomicInteger(); var airports = new AtomicInteger();
        var resolver = new DynamicLocationResolver(directory,(p,q)->{
            if(geocodes.incrementAndGet()==1) throw new ru.tripmind.integration.geoapify.GeoapifyPlaces.Unavailable(true);
            return read(CITY);
        },(p,q)->{airports.incrementAndGet();return read(AIRPORTS);});
        var timeout=resolver.verify("Тель-Авив",false,"IL");
        assertEquals(DynamicLocationResolver.FailureReason.GEO_TIMEOUT,timeout.failure()); assertTrue(timeout.retryable());
        assertNull(timeout.resolution()); assertEquals(1,geocodes.get()); assertEquals(0,airports.get());
        assertTrue(directory.findByAirport("TLV").isEmpty());
        var retried=resolver.verify("Тель-Авив",false,"IL");
        assertNull(retried.failure()); assertFalse(retried.retryable()); assertNotNull(retried.resolution());
        assertEquals(2,geocodes.get()); assertEquals(1,airports.get());
        var cached=resolver.verify("Тель-Авив",false,"IL");
        assertNotNull(cached.resolution()); assertEquals(2,geocodes.get()); assertEquals(1,airports.get());

        var fresh = new PlaceDirectory(JSON);
        DynamicLocationResolver.Query never=(p,q)->{fail("no airports on failed location");return null;};
        var unavailable=new DynamicLocationResolver(fresh,(p,q)->{throw new IllegalStateException("synthetic unavailable");},never)
                .verify("Тель-Авив",false,"IL");
        assertEquals(DynamicLocationResolver.FailureReason.GEO_UNAVAILABLE,unavailable.failure());assertTrue(unavailable.retryable());
        var noMatch=new DynamicLocationResolver(fresh,(p,q)->read("{\"results\":[]}"),never).verify("Тель-Авив",false,"IL");
        assertEquals(DynamicLocationResolver.FailureReason.GEO_NO_MATCH,noMatch.failure());assertFalse(noMatch.retryable());
        var mismatched=new DynamicLocationResolver(fresh,(p,q)->read(CITY),never).verify("Тель-Авив",false,"MX");
        assertEquals(DynamicLocationResolver.FailureReason.GEO_COUNTRY_MISMATCH,mismatched.failure());assertFalse(mismatched.retryable());
        var mismatch=new DynamicLocationResolver(fresh,(p,q)->read(CITY),(p,q)->read("{\"locations\":[]}"))
                .verify("Тель-Авив",false,"IL");
        assertEquals(DynamicLocationResolver.FailureReason.SEARCH_MISMATCH,mismatch.failure());assertFalse(mismatch.retryable());
        var limits=new DynamicLocationResolver(fresh,(p,q)->read(CITY),(p,q)->{throw new ProviderFailure(ProviderFailure.Kind.RATE_LIMIT,429,null);})
                .verify("Тель-Авив",false,"IL");
        assertEquals(DynamicLocationResolver.FailureReason.SEARCH_RATE_LIMIT,limits.failure());assertFalse(limits.retryable());
        var searchTimeout=new DynamicLocationResolver(fresh,(p,q)->read(CITY),(p,q)->{throw new ProviderFailure(ProviderFailure.Kind.TIMEOUT,0,null);})
                .verify("Тель-Авив",false,"IL");
        assertEquals(DynamicLocationResolver.FailureReason.SEARCH_TIMEOUT,searchTimeout.failure());assertTrue(searchTimeout.retryable());
        assertTrue(fresh.findByAirport("TLV").isEmpty());
    }

    @Test
    void declinesMismatchesMalformedAmbiguousAndUnsafeWithoutExtraIo() throws Exception {
        var dir=new PlaceDirectory(JSON);
        var g=new AtomicInteger(); var s=new AtomicInteger();
        var resolver=new DynamicLocationResolver(dir,(p,q)->{g.incrementAndGet(); return read(CITY);},
                (p,q)->{s.incrementAndGet();return read(AIRPORTS.replace("Тель-Авив, Израиль","Тель-Авив, Канада"));});
        assertNull(resolver.resolve("Тель-Авив",false));
        assertEquals(1,g.get()); assertEquals(1,s.get()); assertTrue(dir.findByAirport("TLV").isEmpty());
        for(var bad:List.of("my password secret","user@example.test","Тель-Авив 123","+79999999999")) assertNull(resolver.resolve(bad,false));
        assertEquals(1,g.get()); assertEquals(1,s.get());
        var badGeo=new DynamicLocationResolver(dir,(p,q)->read(CITY.replace("Asia/Jerusalem","Not/AZone")),
                (p,q)->{fail("no SearchAPI for invalid geo");return null;});
        assertNull(badGeo.resolve("Тель-Авив",false));
        var timeout=new DynamicLocationResolver(dir,(p,q)->{throw new IllegalStateException("synthetic timeout");},
                (p,q)->{fail("no SearchAPI after failed geo");return null;});
        assertNull(timeout.resolve("Тель-Авив",false));
        var malformed=new DynamicLocationResolver(dir,(p,q)->read(CITY),(p,q)->read("{\"locations\":{}}"));
        assertNull(malformed.resolve("Тель-Авив",false));
        assertTrue(dir.findByAirport("TLV").isEmpty());
    }
}
