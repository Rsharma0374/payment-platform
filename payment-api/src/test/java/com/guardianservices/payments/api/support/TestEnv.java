package com.guardianservices.payments.api.support;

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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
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
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);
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
        PG.start();
        REDIS.start();
        JWKS.start();
        JWKS.stubFor(get("/jwks.json").willReturn(okJson(new JWKSet(SIGNING_KEY.toPublicJWK()).toString())));
    }

    private TestEnv() {
    }

    /** A connection pool as the schema OWNER, for tests that must do what the runtime role cannot (tamper with audit_log). */
    public static javax.sql.DataSource ownerDataSource() {
        return new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:postgresql://" + PG.getHost() + ":" + PG.getMappedPort(5432) + "/payments_db",
                "payments_owner", "payments_owner_dev");
    }

    public static void register(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",
                () -> "jdbc:postgresql://" + PG.getHost() + ":" + PG.getMappedPort(5432) + "/payments_db");
        // payments_svc has CONNECTION LIMIT 30 (init.sql) and a JVM caches one Spring context per distinct test
        // configuration: a small pool per context keeps the Nth cached context able to connect
        r.add("spring.datasource.hikari.maximum-pool-size", () -> "6");
        r.add("spring.datasource.hikari.minimum-idle", () -> "1");
        r.add("spring.datasource.username", () -> "payments_svc");
        r.add("spring.datasource.password", () -> "payments_dev");
        // Flyway runs as the schema owner (payments_owner); the app connects as the restricted role (payments_svc) (ADR-0018)
        r.add("spring.flyway.user", () -> "payments_owner");
        r.add("spring.flyway.password", () -> "payments_owner_dev");
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        r.add("payments.security.jwks-uri", () -> "http://localhost:" + JWKS.port() + "/jwks.json");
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
