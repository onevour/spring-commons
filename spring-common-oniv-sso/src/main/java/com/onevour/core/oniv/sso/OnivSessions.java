package com.onevour.core.oniv.sso;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bertanya ke Oniv ({issuer}/userinfo) apakah sesi pemilik token masih ada. Hanya saat token dipakai, paling sering
 * sekali per {@link #CACHE} per token: pengguna yang diam tidak menghasilkan panggilan. Hanya jawaban 401 yang berarti
 * berakhir; Oniv yang tidak menjawab tidak mengeluarkan siapa pun dan tidak ditanya lagi selama {@link #DOWN}.
 */
public class OnivSessions {

    static final Duration CACHE = Duration.ofSeconds(60);

    static final Duration DOWN = Duration.ofSeconds(10);

    static final Duration TIMEOUT = Duration.ofSeconds(3);

    static final int LIMIT = 20_000;

    private static final Logger log = LoggerFactory.getLogger(OnivSessions.class);

    private final URI userinfo;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();

    private final Map<String, Answer> answers = new ConcurrentHashMap<>();

    private volatile Instant downUntil = Instant.MIN;

    Clock clock = Clock.systemUTC();

    public OnivSessions(String issuer) {
        this.userinfo = URI.create(issuer.replaceAll("/+$", "") + "/userinfo");
    }

    /** panggilan bersamaan dengan token yang sama (satu halaman memuat banyak data) menunggu satu jawaban */
    public boolean ended(String token) {
        Instant now = clock.instant();
        Answer known = answers.get(token);
        if (known == null || !now.isBefore(known.until)) {
            if (now.isBefore(downUntil)) return false;
            if (answers.size() >= LIMIT) trim(now);
            Answer mine = new Answer(now.plus(CACHE));
            Answer other = known == null ? answers.putIfAbsent(token, mine) : answers.replace(token, known, mine) ? null : answers.get(token);
            if (other == null) {
                mine.ended.complete(ask(token));
                return mine.ended.join();
            }
            known = other;
        }
        return known.ended.join();
    }

    private boolean ask(String token) {
        try {
            HttpRequest request = HttpRequest.newBuilder(userinfo).timeout(TIMEOUT).header("Authorization", "Bearer " + token).GET().build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status >= 500) down("HTTP " + status);
            return status == 401;
        } catch (IOException | RuntimeException e) {
            down(e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private void down(String reason) {
        downUntil = clock.instant().plus(DOWN);
        log.warn("oniv tidak menjawab cek sesi ({}): pengguna tetap masuk, ditanya lagi setelah {} detik", reason, DOWN.getSeconds());
    }

    private void trim(Instant now) {
        answers.values().removeIf(a -> !now.isBefore(a.until));
        if (answers.size() >= LIMIT) answers.clear();
    }

    private static final class Answer {

        private final Instant until;

        private final CompletableFuture<Boolean> ended = new CompletableFuture<>();

        private Answer(Instant until) {
            this.until = until;
        }
    }
}
