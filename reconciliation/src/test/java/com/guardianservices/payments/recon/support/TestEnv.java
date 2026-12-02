package com.guardianservices.payments.recon.support;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * One Postgres (initialised from the real infra/postgres/init.sql, accessed as payments_svc), one Redis and one
 * WireMock JWKS endpoint per test JVM. Tokens are real RS256 JWTs validated by the production decoder.
 */
public final class TestEnv {

    public static final String ISSUER = "https://uam.guardianservices.in";
    private static final String KID = "test-key-1";

    private static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../infra/postgres/init.sql")),
                    "/docker-entrypoint-initdb.d/10-init.sql");
    /** Stands in for both the ledger read API and the UAM login endpoint. */
    public static final WireMockServer LEDGER = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    public static final java.nio.file.Path SETTLEMENT_DIR;
    private static final WireMockServer JWKS = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    private static final RSAKey SIGNING_KEY;
    private static final RSAKey OTHER_KEY;

    static {
        try {
            SIGNING_KEY = new RSAKeyGenerator(2048).keyID(KID).generate();
            OTHER_KEY = new RSAKeyGenerator(2048).keyID(KID).generate();   // same kid, different key: forged tokens
        } catch (JOSEException e) {
            throw new ExceptionInInitializerError(e);
        }
        try {
            SETTLEMENT_DIR = java.nio.file.Files.createTempDirectory("recon-settlement");
        } catch (java.io.IOException e) {
            throw new ExceptionInInitializerError(e);
        }
        PG.start();
        LEDGER.start();
        JWKS.start();
        JWKS.stubFor(get("/jwks.json").willReturn(okJson(new JWKSet(SIGNING_KEY.toPublicJWK()).toString())));
    }

    private TestEnv() {
    }

    public static void register(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",
                () -> "jdbc:postgresql://" + PG.getHost() + ":" + PG.getMappedPort(5432) + "/recon_db");
        r.add("spring.datasource.username", () -> "recon_svc");
        r.add("spring.datasource.password", () -> "recon_dev");
        // Flyway runs as the schema owner (recon_owner); the app connects as the restricted role (recon_svc) (ADR-0018)
        r.add("spring.flyway.user", () -> "recon_owner");
        r.add("spring.flyway.password", () -> "recon_owner_dev");
        r.add("payments.security.jwks-uri", () -> "http://localhost:" + JWKS.port() + "/jwks.json");
        r.add("payments.recon.settlement.dir", SETTLEMENT_DIR::toString);
        r.add("payments.recon.ledger.base-url", () -> "http://localhost:" + LEDGER.port());
        r.add("payments.recon.uam.login-url", () -> "http://localhost:" + LEDGER.port() + "/auth-service/v1/auth/service-token");
        r.add("payments.recon.uam.username", () -> "recon-svc");
        r.add("payments.recon.uam.password", () -> "s3cret-service-password");
    }

    /** Fluent token minting so each test states exactly what is wrong with the token. */
    public static final class Token {
        private final String subject;
        private List<String> roles = List.of();
        private Object rolesClaim;
        private String product = "payments";
        private String issuer = ISSUER;
        private Duration expiresIn = Duration.ofMinutes(10);
        private boolean forged;
        private boolean omitRoles;

        private Token(String subject) {
            this.subject = subject;
        }

        public Token roles(String... r) {
            this.roles = List.of(r);
            return this;
        }

        public Token product(String p) {
            this.product = p;
            return this;
        }

        public Token issuer(String i) {
            this.issuer = i;
            return this;
        }

        public Token expiresIn(Duration d) {
            this.expiresIn = d;
            return this;
        }

        public Token forged() {
            this.forged = true;
            return this;
        }

        public Token withoutRoles() {
            this.omitRoles = true;
            return this;
        }

        public String build() {
            try {
                Date now = new Date();
                JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().subject(subject).issuer(issuer)
                        .issueTime(now).expirationTime(new Date(now.getTime() + expiresIn.toMillis()))
                        .claim("product", product);
                if (!omitRoles) {
                    claims.claim("roles", roles);
                }
                SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KID).build(),
                        claims.build());
                jwt.sign(new RSASSASigner(forged ? OTHER_KEY : SIGNING_KEY));
                return jwt.serialize();
            } catch (JOSEException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public static Token token(String subject) {
        return new Token(subject);
    }

    public static String token(String subject, String... roles) {
        return new Token(subject).roles(roles).build();
    }

    /** An unsigned (alg=none) token, a classic downgrade attack. */
    public static String unsignedToken(String subject, String... roles) {
        String header = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String body = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString((
                "{\"sub\":\"" + subject + "\",\"iss\":\"" + ISSUER + "\",\"product\":\"payments\",\"roles\":[\""
                        + String.join("\",\"", roles) + "\"],\"exp\":" + (System.currentTimeMillis() / 1000 + 600) + "}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return header + "." + body + ".";
    }
}
