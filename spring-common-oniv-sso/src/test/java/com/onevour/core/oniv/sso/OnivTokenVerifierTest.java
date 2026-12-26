package com.onevour.core.oniv.sso;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtException;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OnivTokenVerifierTest {

    static final Instant NOW = Instant.parse("2026-12-26T17:00:00Z");

    final AtomicInteger calls = new AtomicInteger();
    volatile int status = 200;
    volatile String bearer;
    HttpServer oniv;
    OnivSessions sessions;
    OnivTokenVerifier decoder;
    String issuer;
    String t;
    RSAKey key;

    @BeforeEach
    void setUp() throws Exception {
        oniv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        oniv.setExecutor(Executors.newCachedThreadPool());
        oniv.createContext("/userinfo", exchange -> {
            calls.incrementAndGet();
            bearer = exchange.getRequestHeaders().getFirst("Authorization");
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        key = new RSAKeyGenerator(2048).keyID("k1").generate();
        oniv.createContext("/oauth2/jwks", exchange -> {
            byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        oniv.start();
        issuer = "http://127.0.0.1:" + oniv.getAddress().getPort();
        sessions = new OnivSessions(issuer);
        at(Duration.ZERO);
        decoder = new OnivTokenVerifier(issuer, "", "erp-api", "ERP", jwt -> "staff".equals(jwt.getClaimAsString("role")));
        decoder.use(org.springframework.security.oauth2.jwt.NimbusJwtDecoder.withJwkSetUri(issuer + "/oauth2/jwks").build(), sessions);
        t = token(c -> { });
    }

    @AfterEach
    void tearDown() {
        oniv.stop(0);
    }

    void at(Duration later) {
        sessions.clock = Clock.fixed(NOW.plus(later), ZoneOffset.UTC);
    }

    @Test
    void shouldAskOncePerMinuteWhileTheTokenIsUsed() {
        IntStream.range(0, 20).forEach(i -> decoder.verify(t));
        at(OnivSessions.CACHE.minusSeconds(1));
        decoder.verify(t);
        assertThat(calls).hasValue(1);
        assertThat(bearer).isEqualTo("Bearer " + t);

        at(OnivSessions.CACHE);
        decoder.verify(t);
        assertThat(calls).hasValue(2);
    }

    @Test
    void shouldRefuseTheTokenAtMostAMinuteAfterItsSessionEnded() {
        decoder.verify(t);
        status = 401;
        at(OnivSessions.CACHE);
        assertThatThrownBy(() -> decoder.verify(t)).isInstanceOf(BadJwtException.class);
        assertThatThrownBy(() -> decoder.verify(t)).isInstanceOf(BadJwtException.class);
        assertThat(calls).hasValue(2);
    }

    @Test
    void shouldAskOnceWhenOnePageSendsManyRequestsTogether() {
        IntStream.range(0, 32).parallel().forEach(i -> decoder.verify(t));
        assertThat(calls).hasValue(1);
    }

    @Test
    void shouldKeepUsersSignedInWhenOnivAnswersSomethingElse() {
        status = 403;
        decoder.verify(t);
    }

    @Test
    void shouldKeepUsersSignedInAndRestWhenOnivIsDown() {
        status = 503;
        String other = token(c -> c.subject("ani"));
        decoder.verify(t);
        decoder.verify(other);
        assertThat(calls).as("tidak menunggu Oniv untuk setiap pengguna").hasValue(1);

        status = 401;
        at(OnivSessions.DOWN);
        assertThatThrownBy(() -> decoder.verify(other)).isInstanceOf(BadJwtException.class);
    }

    @Test
    void shouldNotAskWhenTheTokenIsNotForThisApi() {
        for (String bad : List.of(token(c -> c.audience("hr-api")), token(c -> c.claim("apps", List.of("HR"))),
                token(c -> c.issuer("https://evil.test")), token(c -> c.expirationTime(Date.from(Instant.now().minusSeconds(600)))))) {
            assertThatThrownBy(() -> decoder.verify(bad)).isInstanceOf(JwtException.class);
        }
        assertThat(calls).hasValue(0);
    }

    @Test
    void shouldAcceptStaffWithoutAppAndTellOnivTokensFromLocalOnes() {
        assertThat(decoder.verify(token(c -> c.claim("apps", List.of()).claim("role", "staff"))).getSubject()).isEqualTo("budi");
        assertThat(decoder.isCentral(t)).isTrue();
        assertThat(decoder.isCentral("not-a-jwt")).isFalse();
    }

    @Test
    void shouldRefuseEveryTokenWhenSsoIsOff() {
        OnivTokenVerifier off = new OnivTokenVerifier("", "", "erp-api", "ERP", jwt -> false);
        assertThat(off.enabled()).isFalse();
        assertThat(off.isCentral(t)).isFalse();
        assertThatThrownBy(() -> off.verify(t)).isInstanceOf(BadJwtException.class);
    }

    private String token(Consumer<JWTClaimsSet.Builder> change) {
        try {
            JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().issuer(issuer).subject("budi").audience("erp-api")
                    .claim("apps", List.of("ERP")).issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(900)));
            change.accept(claims);
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(), claims.build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (com.nimbusds.jose.JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
