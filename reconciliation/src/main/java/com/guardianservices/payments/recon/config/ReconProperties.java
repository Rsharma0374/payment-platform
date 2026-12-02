package com.guardianservices.payments.recon.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code payments.recon.*} (README configuration table, ARCHITECTURE section 11). */
@ConfigurationProperties(prefix = "payments.recon")
public record ReconProperties(
        @DefaultValue("0 30 23 * * *") String cron,
        @DefaultValue("UTC") String zone,
        @DefaultValue Settlement settlement,
        @DefaultValue Ledger ledger,
        @DefaultValue Uam uam) {

    public record Settlement(
            @DefaultValue("filesystem") String source,
            @DefaultValue("./infra/settlement") String dir,
            @DefaultValue("true") boolean requireChecksum,
            @DefaultValue("52428800") long maxBytes,
            @DefaultValue S3 s3) {
    }

    public record S3(
            @DefaultValue("payments-settlement") String bucket,
            @DefaultValue("us-east-1") String region,
            String endpoint,
            String accessKey,
            String secretKey) {
    }

    public record Ledger(@DefaultValue("http://localhost:10012") String baseUrl, @DefaultValue("500") int pageSize) {
    }

    /** The UAM service account used for the ledger read (OPS role). Credentials are never defaulted. */
    public record Uam(
            @DefaultValue("http://localhost:10009/auth-service/v1/auth/service-token") String loginUrl,
            @DefaultValue("payments") String product,
            String username,
            String password) {
    }
}
