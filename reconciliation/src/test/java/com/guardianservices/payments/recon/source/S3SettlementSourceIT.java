package com.guardianservices.payments.recon.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.guardianservices.payments.recon.config.ReconProperties;
import com.guardianservices.payments.recon.matching.SettlementRow;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/** The S3 settlement source against a real S3 API (LocalStack): same checks as the filesystem source. */
class S3SettlementSourceIT {

    private static final String BUCKET = "payments-settlement";
    private static final LocalDate DATE = LocalDate.of(2026, 11, 13);
    private static LocalStackContainer localstack;
    private static S3Client admin;

    @BeforeAll
    static void start() {
        localstack = new LocalStackContainer(DockerImageName.parse("localstack/localstack:3.0"))
                .withServices(LocalStackContainer.Service.S3);
        localstack.start();
        admin = S3Client.builder().endpointOverride(localstack.getEndpoint()).region(Region.of(localstack.getRegion()))
                .forcePathStyle(true).credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(localstack.getAccessKey(), localstack.getSecretKey()))).build();
        admin.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build());
    }

    @AfterAll
    static void stop() {
        admin.close();
        localstack.stop();
    }

    private S3SettlementSource source(boolean requireChecksum, long maxBytes) {
        return new S3SettlementSource(new ReconProperties("0 30 23 * * *", "UTC",
                new ReconProperties.Settlement("s3", "./x", requireChecksum, maxBytes,
                        new ReconProperties.S3(BUCKET, localstack.getRegion(), localstack.getEndpoint().toString(),
                                localstack.getAccessKey(), localstack.getSecretKey())),
                new ReconProperties.Ledger("http://x", 500), new ReconProperties.Uam("http://x", "payments", "u", "p")));
    }

    private void put(String key, byte[] bytes) {
        admin.putObject(PutObjectRequest.builder().bucket(BUCKET).key(key).build(), RequestBody.fromBytes(bytes));
    }

    private static final byte[] CONTENT = "endToEndId,amountMinor,currency,status\nA,5,INR,SETTLED\nB,6,INR,SETTLED\n"
            .getBytes(StandardCharsets.UTF_8);

    @Test
    void loadsAndVerifiesAFileFromTheBucket() {
        put("settlement-2026-11-13.csv", CONTENT);
        put("settlement-2026-11-13.csv.sha256", (SettlementIntegrity.sha256(CONTENT) + "  settlement-2026-11-13.csv\n").getBytes());

        SettlementFile file = source(true, 10_000).load(DATE).orElseThrow();

        assertThat(file.content()).isEqualTo(CONTENT);
        assertThat(file.sha256()).isEqualTo(SettlementIntegrity.sha256(CONTENT));
        List<SettlementRow> rows = new SettlementCsvParser().parse(file.content());
        assertThat(rows).extracting(SettlementRow::endToEndId).containsExactly("A", "B");
    }

    @Test
    void aMissingObjectIsEmptyAndATamperedOneIsRefused() {
        assertThat(source(true, 10_000).load(DATE.minusDays(5))).isEmpty();

        LocalDate date = DATE.plusDays(1);
        put("settlement-" + date + ".csv", CONTENT);
        put("settlement-" + date + ".csv.sha256", ("0".repeat(64)).getBytes());
        assertThatThrownBy(() -> source(true, 10_000).load(date)).isInstanceOf(SettlementInputException.class)
                .hasMessageContaining("Checksum mismatch");
    }

    @Test
    void theManifestAndSizeRulesApplyToS3Too() {
        LocalDate date = DATE.plusDays(2);
        put("settlement-" + date + ".csv", CONTENT);
        assertThatThrownBy(() -> source(true, 10_000).load(date)).isInstanceOf(SettlementInputException.class)
                .hasMessageContaining("No checksum manifest");
        assertThat(source(false, 10_000).load(date)).isPresent();
        assertThatThrownBy(() -> source(false, 10).load(date)).isInstanceOf(SettlementInputException.class)
                .hasMessageContaining("limit");
    }

    @Test
    void anUnreachableS3IsReportedNotSwallowed() {
        S3SettlementSource dead = new S3SettlementSource(new ReconProperties("0 30 23 * * *", "UTC",
                new ReconProperties.Settlement("s3", "./x", true, 1000,
                        new ReconProperties.S3(BUCKET, "us-east-1", "http://localhost:1", "k", "s")),
                new ReconProperties.Ledger("http://x", 500), new ReconProperties.Uam("http://x", "payments", "u", "p")));
        assertThatThrownBy(() -> dead.load(DATE)).isInstanceOf(SettlementInputException.class);
    }
}
