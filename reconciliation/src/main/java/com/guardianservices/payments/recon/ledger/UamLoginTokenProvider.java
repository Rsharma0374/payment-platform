package com.guardianservices.payments.recon.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.recon.config.ReconProperties;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Obtains a token for the reconciliation service account from UAM's machine-to-machine endpoint
 * ({@code POST /auth-service/v1/auth/service-token} with productName, username = the service account id, password = its
 * secret -> {@code accessToken}; no CAPTCHA, MFA or session) and caches it until shortly before it expires. The expiry is read
 * from the token only to schedule the refresh; the ledger validates the token itself.
 */
@Slf4j
@Component
public class UamLoginTokenProvider implements ServiceTokenProvider {

    private static final Duration REFRESH_MARGIN = Duration.ofSeconds(60);
    private static final Duration FALLBACK_TTL = Duration.ofMinutes(5);

    private final ReconProperties.Uam uam;
    private final RestClient http;
    private final ObjectMapper mapper;
    private String token;
    private Instant refreshAt = Instant.EPOCH;

    private final Retry retry;

    public UamLoginTokenProvider(ReconProperties props, ObjectMapper mapper, RetryRegistry retries) {
        this.uam = props.uam();
        this.mapper = mapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) Duration.ofSeconds(2).toMillis());
        factory.setReadTimeout((int) Duration.ofSeconds(10).toMillis());
        this.http = RestClient.builder().requestFactory(factory).build();
        this.retry = retries.retry("uam-login", () -> RetryConfig.from(retries.getDefaultConfig())
                .retryOnException(e -> e instanceof LedgerUnavailableException l && l.isRetryable()).build());
    }

    @Override
    public synchronized String token() {
        if (token == null || Instant.now().isAfter(refreshAt)) {
            login();
        }
        return token;
    }

    @Override
    public synchronized void invalidate() {
        token = null;
        refreshAt = Instant.EPOCH;
    }

    private void login() {
        if (uam.username() == null || uam.username().isBlank() || uam.password() == null || uam.password().isBlank()) {
            throw new LedgerUnavailableException("The reconciliation service account is not configured "
                    + "(RECON_SERVICE_USERNAME / RECON_SERVICE_PASSWORD)");
        }
        Login login = retry.executeSupplier(this::loginOnce);
        this.token = login.token();                       // assigned here, under the caller's lock
        this.refreshAt = login.refreshAt();
        log.info("Obtained a UAM service-account token for {}", uam.username());
    }

    /** A successful login: the token and when to refresh it. */
    private record Login(String token, Instant refreshAt) {
    }

    private Login loginOnce() {
        try {
            JsonNode body = http.post().uri(uam.loginUrl()).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("productName", uam.product(), "username", uam.username(),
                            "password", uam.password()))
                    .retrieve().body(JsonNode.class);
            String access = body == null ? null : body.path("accessToken").asText(null);
            if (access == null || access.isBlank()) {
                throw new LedgerUnavailableException("UAM login returned no accessToken");
            }
            return new Login(access, expiryOf(access).minus(REFRESH_MARGIN));
        } catch (RestClientResponseException e) {
            // wrong credentials (4xx) never improve by retrying; a 5xx may. The text never contains the password.
            String message = "UAM login failed: " + e.getMessage();
            throw e.getStatusCode().is4xxClientError() ? new LedgerUnavailableException(message, e)
                    : LedgerUnavailableException.transientFailure(message, e);
        } catch (RestClientException e) {
            throw LedgerUnavailableException.transientFailure("UAM login failed: " + e.getMessage(), e);
        }
    }

    private Instant expiryOf(String jwt) {
        try {
            String[] parts = jwt.split("\\.");
            JsonNode claims = mapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
            return claims.hasNonNull("exp") ? Instant.ofEpochSecond(claims.get("exp").asLong())
                    : Instant.now().plus(FALLBACK_TTL);
        } catch (Exception e) {
            return Instant.now().plus(FALLBACK_TTL);
        }
    }
}
