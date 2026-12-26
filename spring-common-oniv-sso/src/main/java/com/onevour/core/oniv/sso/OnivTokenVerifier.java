package com.onevour.core.oniv.sso;

import com.nimbusds.jwt.JWTParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.text.ParseException;
import java.util.Collection;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Pemeriksaan access token Oniv yang sama untuk semua API: tanda tangan (kunci publik JWKS, di-cache), issuer, masa
 * berlaku, aud = API ini, apps berisi aplikasi ini (atau token staf menurut aturan API), lalu sesinya belum diakhiri di
 * Oniv ({@link OnivSessions}). Aturan baru ditambah di sini, API cukup menaikkan versi library. Issuer kosong = SSO mati.
 */
public class OnivTokenVerifier {

    public static final String CLAIM_APPS = "apps";

    private static final Logger log = LoggerFactory.getLogger(OnivTokenVerifier.class);

    private final String issuer;

    private final OAuth2TokenValidator<Jwt> rules;

    private NimbusJwtDecoder decoder;

    private OnivSessions sessions;

    /**
     * @param issuer    issuer Oniv, mis. https://account.oniv.id; kosong = semua token dianggap token lama aplikasi
     * @param jwkSetUri kosong = {issuer}/oauth2/jwks
     * @param audience  sso.audience klien Oniv untuk API ini
     * @param app       kode produk yang wajib ada di claim apps
     * @param staff     token staf Oniv yang boleh masuk tanpa apps
     */
    public OnivTokenVerifier(String issuer, String jwkSetUri, String audience, String app, Predicate<Jwt> staff) {
        this.issuer = blank(issuer) ? null : issuer.trim();
        this.rules = this.issuer == null ? null : new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(this.issuer),
                rule(jwt -> jwt.getAudience() != null && jwt.getAudience().contains(audience), "token bukan untuk " + audience),
                rule(jwt -> hasApp(jwt, app) || staff.test(jwt), "token tanpa akses " + app));
        if (this.issuer == null) {
            log.info("SSO Oniv mati (issuer kosong): hanya token lama yang diterima");
            return;
        }
        String base = this.issuer.replaceAll("/+$", "");
        use(NimbusJwtDecoder.withJwkSetUri(blank(jwkSetUri) ? base + "/oauth2/jwks" : jwkSetUri.trim()).build(), new OnivSessions(base));
    }

    /** test: decoder berkunci lokal, tanpa bertanya ke Oniv; aturan lain tetap berlaku */
    public void use(NimbusJwtDecoder base) {
        use(base, null);
    }

    void use(NimbusJwtDecoder base, OnivSessions sessions) {
        base.setJwtValidator(rules);
        this.decoder = base;
        this.sessions = sessions;
    }

    public boolean enabled() {
        return issuer != null;
    }

    /** issuer token (belum diverifikasi) sama dengan Oniv; hanya untuk memilih jalur, {@link #verify} yang memeriksa */
    public boolean isCentral(String token) {
        if (!enabled()) return false;
        try {
            return Objects.equals(issuer, JWTParser.parse(token).getJWTClaimsSet().getIssuer());
        } catch (ParseException | RuntimeException e) {
            return false;
        }
    }

    /** @throws JwtException token tidak sah, atau sesinya sudah diakhiri di Oniv: jawab 401 */
    public Jwt verify(String token) {
        if (!enabled()) throw new BadJwtException("SSO tidak aktif");
        Jwt jwt = decoder.decode(token);
        if (sessions != null && sessions.ended(token)) throw new BadJwtException("sesi oniv sudah berakhir");
        return jwt;
    }

    private static OAuth2TokenValidator<Jwt> rule(Predicate<Jwt> ok, String failure) {
        return jwt -> ok.test(jwt) ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", failure, null));
    }

    private static boolean hasApp(Jwt jwt, String app) {
        Object apps = jwt.getClaim(CLAIM_APPS);
        return apps instanceof Collection && ((Collection<?>) apps).contains(app);
    }

    private static boolean blank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
