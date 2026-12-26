package com.videosniffer.http;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitTest {

    @Test
    void parsesRetryAfterInSecondsOrAsHttpDate() {
        Instant now = Instant.parse("2026-12-26T10:00:00Z");

        assertThat(HttpStatusException.parseRetryAfter("30", now)).isEqualTo(Duration.ofSeconds(30));
        assertThat(HttpStatusException.parseRetryAfter("Sat, 26 Dec 2026 10:01:30 GMT", now))
                .isEqualTo(Duration.ofSeconds(90));
        assertThat(HttpStatusException.parseRetryAfter("Sat, 26 Dec 2026 09:00:00 GMT", now)).isZero();
        assertThat(HttpStatusException.parseRetryAfter("bientôt", now)).isNull();
        assertThat(HttpStatusException.parseRetryAfter(null, now)).isNull();
    }

    @Test
    void backoffGrowsAndIsCapped() {
        assertThat(HttpFetcher.backoff(1)).isBetween(Duration.ofSeconds(2), Duration.ofMillis(3000));
        assertThat(HttpFetcher.backoff(3)).isBetween(Duration.ofSeconds(8), Duration.ofMillis(9000));
        assertThat(HttpFetcher.backoff(20)).isBetween(Duration.ofSeconds(60), Duration.ofMillis(61000));
    }

    @Test
    void halvesConcurrencyOncePerWaveThenRecovers() {
        HostThrottle throttle = new HostThrottle(8);

        throttle.rateLimited("cdn", Duration.ofMillis(200));
        throttle.rateLimited("cdn", Duration.ofMillis(200)); // même vague : pas de deuxième réduction
        assertThat(throttle.limit("cdn")).isEqualTo(4);
        assertThat(throttle.limit("autre")).isEqualTo(8);

        for (int i = 0; i < HostThrottle.SUCCESSES_BEFORE_INCREASE; i++) {
            throttle.release("cdn", true);
        }
        assertThat(throttle.limit("cdn")).isEqualTo(5);
    }

    @Test
    void blocksAllRequestsToTheHostDuringThePause() throws Exception {
        HostThrottle throttle = new HostThrottle(4);
        throttle.rateLimited("cdn", Duration.ofMillis(300));

        long start = System.nanoTime();
        throttle.acquire("cdn");
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        throttle.release("cdn", true);

        assertThat(waitedMs).isGreaterThanOrEqualTo(250);
    }

    @Test
    void limitsSimultaneousRequests() throws Exception {
        HostThrottle throttle = new HostThrottle(1);
        throttle.acquire("cdn");

        CountDownLatch acquired = new CountDownLatch(1);
        Thread other = Thread.ofVirtual().start(() -> {
            try {
                throttle.acquire("cdn");
                acquired.countDown();
            } catch (InterruptedException ignored) {
            }
        });

        assertThat(acquired.await(200, TimeUnit.MILLISECONDS)).isFalse();
        throttle.release("cdn", true);
        assertThat(acquired.await(2, TimeUnit.SECONDS)).isTrue();
        other.join();
    }
}
