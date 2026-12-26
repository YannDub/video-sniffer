package com.videosniffer.http;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Régule les requêtes envoyées à un même hôte quand il répond HTTP 429 (trop de requêtes).
 * <ul>
 *   <li><b>Pause commune</b> : après un 429, plus aucune requête ne part vers cet hôte avant la fin du délai
 *       ({@code Retry-After} ou backoff), au lieu que chaque worker continue à insister de son côté.</li>
 *   <li><b>Concurrence adaptative</b> : le nombre de requêtes simultanées est divisé par deux à chaque vague de
 *       429, puis remonte d'une unité tous les {@value #SUCCESSES_BEFORE_INCREASE} succès.</li>
 * </ul>
 * Partagé par tous les téléchargements : deux jobs vers le même hôte se répartissent la même limite.
 */
final class HostThrottle {

    static final int SUCCESSES_BEFORE_INCREASE = 20;

    private final int maxConcurrency;
    private final Map<String, Host> hosts = new ConcurrentHashMap<>();

    HostThrottle(int maxConcurrency) {
        this.maxConcurrency = Math.max(1, maxConcurrency);
    }

    /** Attend la fin d'une éventuelle pause puis qu'une place se libère pour cet hôte. */
    void acquire(String host) throws InterruptedException {
        host(host).acquire();
    }

    /** Libère la place prise par {@link #acquire}. */
    void release(String host, boolean success) {
        host(host).release(success);
    }

    /** Signale un 429 : met l'hôte en pause pour {@code pause} et réduit sa concurrence. */
    void rateLimited(String host, Duration pause) {
        host(host).rateLimited(pause);
    }

    int limit(String host) {
        return host(host).limit();
    }

    private Host host(String host) {
        return hosts.computeIfAbsent(host == null ? "" : host, h -> new Host(maxConcurrency));
    }

    private static final class Host {
        private final int max;
        private int limit;
        private int active;
        private int successes;
        private long pausedUntil = System.nanoTime();

        Host(int max) {
            this.max = max;
            this.limit = max;
        }

        synchronized void acquire() throws InterruptedException {
            while (true) {
                long wait = pausedUntil - System.nanoTime();
                if (wait > 0) {
                    TimeUnit.NANOSECONDS.timedWait(this, wait);
                } else if (active < limit) {
                    active++;
                    return;
                } else {
                    wait();
                }
            }
        }

        synchronized void release(boolean success) {
            active--;
            if (success && limit < max && ++successes >= SUCCESSES_BEFORE_INCREASE) {
                limit++;
                successes = 0;
            }
            notifyAll();
        }

        synchronized void rateLimited(Duration pause) {
            long now = System.nanoTime();
            // Plusieurs workers reçoivent souvent un 429 dans la même vague : on ne réduit qu'une fois par pause.
            if (now - pausedUntil >= 0) {
                limit = Math.max(1, limit / 2);
            }
            successes = 0;
            long until = now + pause.toNanos();
            if (until - pausedUntil > 0) pausedUntil = until;
            notifyAll();
        }

        synchronized int limit() {
            return limit;
        }
    }
}
