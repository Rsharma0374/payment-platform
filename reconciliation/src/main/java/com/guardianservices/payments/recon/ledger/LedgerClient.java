package com.guardianservices.payments.recon.ledger;

import com.guardianservices.payments.recon.config.ReconProperties;
import com.guardianservices.payments.recon.matching.LedgerPosting;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Reads the day's SETTLEMENT-account postings from the ledger read API, page by page, as the service account. */
@Slf4j
@Component
public class LedgerClient {

    private static final int MAX_PAGES = 10_000;

    private final RestClient http;
    private final ServiceTokenProvider tokens;
    private final int pageSize;
    private final Retry retry;

    public LedgerClient(ReconProperties props, ServiceTokenProvider tokens, RetryRegistry retries) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) Duration.ofSeconds(2).toMillis());
        factory.setReadTimeout((int) Duration.ofSeconds(20).toMillis());
        this.http = RestClient.builder().baseUrl(props.ledger().baseUrl()).requestFactory(factory).build();
        this.tokens = tokens;
        this.pageSize = props.ledger().pageSize();
        // transient failures only, with the registry's exponential backoff + jitter; 4xx never retries
        this.retry = retries.retry("ledger-read", () -> RetryConfig.from(retries.getDefaultConfig())
                .retryOnException(e -> e instanceof LedgerUnavailableException l && l.isRetryable()).build());
    }

    public List<LedgerPosting> settlementPostings(LocalDate date) {
        List<LedgerPosting> all = new ArrayList<>();
        long after = 0;
        for (int page = 0; page < MAX_PAGES; page++) {
            LedgerPage p = fetch(date, after);
            all.addAll(p.postings());
            if (p.nextAfterId() == null) {
                log.info("Read {} settlement postings for {} in {} page(s)", all.size(), date, page + 1);
                return all;
            }
            if (p.nextAfterId() <= after) {
                throw new LedgerUnavailableException("The ledger returned a cursor that does not advance");
            }
            after = p.nextAfterId();
        }
        throw new LedgerUnavailableException("The ledger returned more than " + MAX_PAGES + " pages");
    }

    private LedgerPage fetch(LocalDate date, long after) {
        for (int attempt = 1; ; attempt++) {
            try {
                return retry.executeSupplier(() -> fetchOnce(date, after));
            } catch (LedgerUnavailableException e) {
                // a 401 means our cached token went stale: log in again once, then give up
                if (attempt == 1 && e.getMessage().endsWith("401")) {
                    tokens.invalidate();
                    continue;
                }
                throw e;
            }
        }
    }

    private LedgerPage fetchOnce(LocalDate date, long after) {
        try {
            LedgerPage page = http.get().uri("/api/v1/ledger/settlement-postings?date={d}&afterId={a}&limit={l}",
                            date, after, pageSize)
                    .headers(h -> h.setBearerAuth(tokens.token()))
                    .retrieve()
                    .onStatus(HttpStatusCode::isError, (req, res) -> {
                        int status = res.getStatusCode().value();
                        String message = "The ledger answered " + status;
                        throw status >= 500 || status == 429 || status == 408
                                ? LedgerUnavailableException.transientFailure(message, null)
                                : new LedgerUnavailableException(message);
                    })
                    .body(LedgerPage.class);
            if (page == null || page.postings() == null) {
                throw new LedgerUnavailableException("The ledger returned an empty response");
            }
            return page;
        } catch (RestClientException e) {
            throw LedgerUnavailableException.transientFailure("Cannot reach the ledger: " + e.getMessage(), e);
        }
    }
}
