package com.guardianservices.testsupport;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test-only endpoint that runs a 5 s statement, to prove the 2 s repository budget cancels it. Lives outside the
 * application's component-scan root so only tests that {@code @Import} it ever see it.
 */
@RestController
public class SlowEndpoint {

    private final JdbcTemplate jdbc;

    public SlowEndpoint(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/test/slow")
    @PreAuthorize("hasRole('OPS')")
    public String slow() {
        jdbc.queryForList("SELECT pg_sleep(5)");
        return "done";
    }
}
