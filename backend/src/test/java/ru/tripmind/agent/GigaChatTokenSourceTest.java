package ru.tripmind.agent;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;

class GigaChatTokenSourceTest {
    @Test
    void refreshesBeforeExpiryAndDoesNotCacheRejectedResponse() {
        var count = new AtomicInteger();
        // Первая попытка получает почти истёкший токен, вторая — полный срок.
        var tokens = new GigaChatTokenSource(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), () -> {
            long expiry = count.incrementAndGet() == 1 ? 60000 : 1800000;
            return ("{\"access_token\":\"example_token_12345\",\"expires_at\":" + expiry + "}")
                    .getBytes(StandardCharsets.UTF_8);
        }, JsonMapper.builder().build());
        assertThat(count.get()).isZero();
        assertThatThrownBy(tokens::get).isInstanceOf(IllegalStateException.class);
        assertThat(tokens.get()).isEqualTo("example_token_12345");
        assertThat(tokens.get()).isEqualTo("example_token_12345");
        assertThat(count.get()).isEqualTo(2);
    }
}
