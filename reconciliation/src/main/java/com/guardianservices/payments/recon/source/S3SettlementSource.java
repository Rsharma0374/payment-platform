package com.guardianservices.payments.recon.source;

import com.guardianservices.payments.recon.config.ReconProperties;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** Reads the same two objects from an S3 bucket (LocalStack in dev). */
@Component
@ConditionalOnProperty(name = "payments.recon.settlement.source", havingValue = "s3")
public class S3SettlementSource implements SettlementSource, AutoCloseable {

    private final S3Client s3;
    private final String bucket;
    private final boolean requireChecksum;
    private final long maxBytes;

    public S3SettlementSource(ReconProperties props) {
        ReconProperties.S3 cfg = props.settlement().s3();
        var builder = S3Client.builder().region(Region.of(cfg.region()));
        if (cfg.endpoint() != null && !cfg.endpoint().isBlank()) {
            builder.endpointOverride(URI.create(cfg.endpoint())).forcePathStyle(true);
        }
        if (cfg.accessKey() != null && !cfg.accessKey().isBlank()) {
            builder.credentialsProvider(StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(cfg.accessKey(), cfg.secretKey())));
        }
        this.s3 = builder.build();
        this.bucket = cfg.bucket();
        this.requireChecksum = props.settlement().requireChecksum();
        this.maxBytes = props.settlement().maxBytes();
    }

    @Override
    public Optional<SettlementFile> load(LocalDate date) {
        String name = SettlementIntegrity.fileName(date);
        try {
            long size = s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(name).build()).contentLength();
            if (size > maxBytes) {
                throw new SettlementInputException(name + " is " + size + " bytes; the limit is " + maxBytes);
            }
            ResponseBytes<GetObjectResponse> object = s3.getObjectAsBytes(
                    GetObjectRequest.builder().bucket(bucket).key(name).build());
            byte[] content = object.asByteArray();
            SettlementIntegrity.verify(name, content, manifest(SettlementIntegrity.manifestName(date)), requireChecksum);
            return Optional.of(new SettlementFile(date, name, content, SettlementIntegrity.sha256(content)));
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw new SettlementInputException("S3 error reading " + name + ": " + e.awsErrorDetails().errorMessage(), e);
        } catch (SdkException e) {
            throw new SettlementInputException("Cannot reach S3 for " + name + ": " + e.getMessage(), e);
        }
    }

    private String manifest(String key) {
        try {
            return new String(s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build())
                    .asByteArray(), StandardCharsets.UTF_8);
        } catch (NoSuchKeyException e) {
            return null;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return null;
            }
            throw e;
        }
    }

    @Override
    public void close() throws IOException {
        s3.close();
    }
}
