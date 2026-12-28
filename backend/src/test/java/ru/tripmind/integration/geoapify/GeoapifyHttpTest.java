package ru.tripmind.integration.geoapify;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class GeoapifyHttpTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String SYNTHETIC = "synthetic-test-credential";
    private static final List<String> ROUTING = List.of("v1", "routing");
    private static final Map<String, String> PARAMS = Map.of("mode", "walk", "units", "metric", "format", "geojson",
            "waypoints", "41.01,28.97|41.02,28.98");

    @Test
    void sendsOnlyFixedHttpsAndDoesNotReadRedirectOrExposeCredentials() {
        AtomicInteger connections = new AtomicInteger();
        var gateway = new GeoapifyHttp(SYNTHETIC, JSON, address -> {
            connections.incrementAndGet();
            assertEquals("https", address.getScheme());
            assertEquals("api.geoapify.com", address.getHost());
            assertEquals("/v1/routing", address.getPath());
            assertTrue(address.getQuery().contains("apiKey=" + SYNTHETIC));
            assertTrue(address.getRawQuery().contains("%7C"));
            return new Fake(address.toURL(), 302, null) {
                @Override public int getResponseCode() {
                    assertFalse(getInstanceFollowRedirects());
                    assertTrue(getConnectTimeout() > 0 && getReadTimeout() > 0);
                    return super.getResponseCode();
                }
            };
        });
        var error = assertThrows(GeoapifyPlaces.Unavailable.class, () -> gateway.get(ROUTING, PARAMS));
        assertEquals(1, connections.get());
        assertFalse(error.getMessage().contains(SYNTHETIC));
        assertNull(error.getCause());
        assertThrows(GeoapifyPlaces.Unavailable.class, () -> gateway.get(List.of("https://example.test"), PARAMS));
        assertEquals(1, connections.get());
    }

    @Test
    void geocodingUsesOnlyFixedOriginAndAllowedParams() {
        AtomicInteger hits = new AtomicInteger();
        var gateway = new GeoapifyHttp(SYNTHETIC, JSON, address -> {
            hits.incrementAndGet();
            assertEquals("https", address.getScheme());
            assertEquals("api.geoapify.com", address.getHost());
            assertEquals("/v1/geocode/search", address.getPath());
            assertTrue(address.getQuery().contains("apiKey=" + SYNTHETIC));
            assertTrue(address.getRawQuery().contains("text=%D0%98"));
            return new Fake(address.toURL(), 200, "{\"results\":[]}");
        });
        var path=List.of("v1","geocode","search");
        var params=Map.of("text","Израиль","lang","ru","limit","3","format","json");
        assertTrue(gateway.get(path,params).path("results").isArray());
        assertThrows(GeoapifyPlaces.Unavailable.class, () -> gateway.get(path,
                Map.of("text",SYNTHETIC,"lang","ru","limit","3","format","json")));
        var filtered = new java.util.HashMap<>(params);
        filtered.put("filter","countrycode:mx");
        assertTrue(gateway.get(path,filtered).path("results").isArray());
        for (String forbidden : List.of("countrycode:zz","countrycode:MX","countrycode:mx,de","rect:1,2,3,4")) {
            filtered.put("filter",forbidden);
            assertThrows(GeoapifyPlaces.Unavailable.class, () -> gateway.get(path,filtered));
        }
        assertEquals(2,hits.get());
    }

    @Test
    void patientModeOnlyExtendsGeocodeTimeoutsAndDoesNotRetry() {
        AtomicInteger calls = new AtomicInteger();
        var gateway = new GeoapifyHttp(SYNTHETIC, JSON, address -> {
            calls.incrementAndGet();
            boolean geo = address.getPath().equals("/v1/geocode/search");
            return new Fake(address.toURL(),200,"{}") {
                @Override public int getResponseCode() {
                    assertEquals(geo ? 3000 : 2000, getConnectTimeout());
                    assertEquals(geo ? 10000 : 5000, getReadTimeout());
                    return super.getResponseCode();
                }
            };
        }, true);
        gateway.get(List.of("v1","geocode","search"),Map.of("text","Мехико","lang","ru","limit","3","format","json"));
        gateway.get(ROUTING,PARAMS);
        assertEquals(2,calls.get());
    }

    @Test
    void oversizeAndReflectedCredentialAreRejectedWithoutSendingAnotherRequest() {
        assertThrows(GeoapifyPlaces.Unavailable.class, () ->
                new GeoapifyHttp(SYNTHETIC, JSON, address -> new Fake(address.toURL(), 200,
                        "{\"features\":[],\"secret\":\"" + SYNTHETIC + "\"}"))
                        .get(ROUTING, PARAMS));
        assertThrows(GeoapifyPlaces.Unavailable.class, () ->
                new GeoapifyHttp(SYNTHETIC, JSON, address -> new Fake(address.toURL(), 200, null) {
                    @Override public long getContentLengthLong() { return 2L * 1024 * 1024 + 1; }
                }).get(ROUTING, PARAMS));
    }

    private static class Fake extends HttpURLConnection {
        private final int status;
        private final String body;
        Fake(URL url, int status, String body) {
            super(url);
            this.status = status;
            this.body = body;
        }
        @Override public int getResponseCode() { return status; }
        @Override public InputStream getInputStream() throws IOException {
            if (body == null) {
                throw new AssertionError("Тело перенаправления или переполнения прочитано");
            }
            return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        }
        @Override public void disconnect() { }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() { }
    }
}
