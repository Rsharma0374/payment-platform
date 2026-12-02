package com.guardianservices.payments.recon.source;

import com.guardianservices.payments.recon.config.ReconProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Reads {@code settlement-YYYY-MM-DD.csv} (+ {@code .sha256}) from a directory, e.g. {@code infra/settlement/}. */
@Component
@ConditionalOnProperty(name = "payments.recon.settlement.source", havingValue = "filesystem", matchIfMissing = true)
public class FilesystemSettlementSource implements SettlementSource {

    private final Path dir;
    private final boolean requireChecksum;
    private final long maxBytes;

    public FilesystemSettlementSource(ReconProperties props) {
        this.dir = Path.of(props.settlement().dir()).toAbsolutePath().normalize();
        this.requireChecksum = props.settlement().requireChecksum();
        this.maxBytes = props.settlement().maxBytes();
    }

    @Override
    public Optional<SettlementFile> load(LocalDate date) {
        String name = SettlementIntegrity.fileName(date);
        Path file = dir.resolve(name).normalize();
        if (!file.startsWith(dir)) {
            throw new SettlementInputException("Refusing a settlement path outside " + dir);
        }
        try {
            long size = Files.size(file);
            if (size > maxBytes) {
                throw new SettlementInputException(name + " is " + size + " bytes; the limit is " + maxBytes);
            }
            byte[] content = Files.readAllBytes(file);
            Path manifestFile = dir.resolve(SettlementIntegrity.manifestName(date)).normalize();
            String manifest = Files.exists(manifestFile) ? Files.readString(manifestFile, StandardCharsets.UTF_8) : null;
            SettlementIntegrity.verify(name, content, manifest, requireChecksum);
            return Optional.of(new SettlementFile(date, name, content, SettlementIntegrity.sha256(content)));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new SettlementInputException("Cannot read " + name + ": " + e.getMessage(), e);
        }
    }
}
