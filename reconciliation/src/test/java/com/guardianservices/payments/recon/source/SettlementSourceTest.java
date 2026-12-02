package com.guardianservices.payments.recon.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.guardianservices.payments.recon.config.ReconProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The checksum manifest and size limit (SECURITY A1: tampered or replayed settlement files). */
class SettlementSourceTest {

    private static final LocalDate DATE = LocalDate.of(2026, 11, 13);
    private static final byte[] CONTENT = "endToEndId,amountMinor,currency,status\nA,5,INR,SETTLED\n"
            .getBytes(StandardCharsets.UTF_8);

    @TempDir Path dir;

    private FilesystemSettlementSource source(boolean requireChecksum, long maxBytes) {
        return new FilesystemSettlementSource(new ReconProperties("0 30 23 * * *", "UTC",
                new ReconProperties.Settlement("filesystem", dir.toString(), requireChecksum, maxBytes,
                        new ReconProperties.S3("b", "us-east-1", null, null, null)),
                new ReconProperties.Ledger("http://x", 500), new ReconProperties.Uam("http://x", "payments", "u", "p")));
    }

    private void write(String name, byte[] content) throws IOException {
        Files.write(dir.resolve(name), content);
    }

    @Test
    void loadsAFileWhoseManifestMatches() throws IOException {
        write("settlement-2026-11-13.csv", CONTENT);
        write("settlement-2026-11-13.csv.sha256", (SettlementIntegrity.sha256(CONTENT) + "\n").getBytes());

        Optional<SettlementFile> file = source(true, 1_000).load(DATE);

        assertThat(file).isPresent();
        assertThat(file.get().content()).isEqualTo(CONTENT);
        assertThat(file.get().sha256()).isEqualTo(SettlementIntegrity.sha256(CONTENT));
        assertThat(file.get().name()).isEqualTo("settlement-2026-11-13.csv");
        assertThat(file.get().date()).isEqualTo(DATE);
    }

    @Test
    void acceptsTheSha256sumOutputFormatAndUpperCaseHex() throws IOException {
        write("settlement-2026-11-13.csv", CONTENT);
        String digest = SettlementIntegrity.sha256(CONTENT);
        write("settlement-2026-11-13.csv.sha256", (digest + "  settlement-2026-11-13.csv\n").getBytes());
        assertThat(source(true, 1_000).load(DATE)).isPresent();
        write("settlement-2026-11-13.csv.sha256", (digest.toUpperCase() + " *settlement-2026-11-13.csv").getBytes());
        assertThat(source(true, 1_000).load(DATE)).isPresent();
    }

    @Test
    void aFileThatDoesNotMatchItsManifestIsRefused() throws IOException {
        write("settlement-2026-11-13.csv", CONTENT);
        write("settlement-2026-11-13.csv.sha256", ("0".repeat(64)).getBytes());
        assertThatThrownBy(() -> source(true, 1_000).load(DATE)).isInstanceOf(SettlementInputException.class)
                .hasMessageContaining("Checksum mismatch");
        // a single flipped byte in the data is enough
        byte[] tampered = CONTENT.clone();
        tampered[tampered.length - 3] = '9';
        write("settlement-2026-11-13.csv", tampered);
        write("settlement-2026-11-13.csv.sha256", SettlementIntegrity.sha256(CONTENT).getBytes());
        assertThatThrownBy(() -> source(true, 1_000).load(DATE)).isInstanceOf(SettlementInputException.class);
    }

    @Test
    void aMalformedManifestIsRefused() throws IOException {
        write("settlement-2026-11-13.csv", CONTENT);
        for (String bad : new String[] {"", "not a digest", "abc123", "z".repeat(64), SettlementIntegrity.sha256(CONTENT) + "x"}) {
            write("settlement-2026-11-13.csv.sha256", bad.getBytes());
            assertThatThrownBy(() -> source(true, 1_000).load(DATE)).as(bad).isInstanceOf(SettlementInputException.class);
        }
    }

    @Test
    void aMissingManifestIsAnErrorUnlessNotRequired() throws IOException {
        write("settlement-2026-11-13.csv", CONTENT);
        assertThatThrownBy(() -> source(true, 1_000).load(DATE)).isInstanceOf(SettlementInputException.class)
                .hasMessageContaining("No checksum manifest");
        assertThat(source(false, 1_000).load(DATE)).isPresent();
    }

    @Test
    void aPresentManifestIsCheckedEvenWhenNotRequired() throws IOException {
        write("settlement-2026-11-13.csv", CONTENT);
        write("settlement-2026-11-13.csv.sha256", ("f".repeat(64)).getBytes());
        assertThatThrownBy(() -> source(false, 1_000).load(DATE)).isInstanceOf(SettlementInputException.class);
    }

    @Test
    void noFileForTheDateIsEmptyNotAnError() {
        assertThat(source(true, 1_000).load(DATE)).isEmpty();
        assertThat(source(true, 1_000).load(DATE.minusDays(1))).isEmpty();
    }

    @Test
    void anOversizedFileIsRefusedBeforeItIsRead() throws IOException {
        write("settlement-2026-11-13.csv", CONTENT);
        assertThatThrownBy(() -> source(false, CONTENT.length - 1).load(DATE)).isInstanceOf(SettlementInputException.class)
                .hasMessageContaining("limit");
        assertThat(source(false, CONTENT.length).load(DATE)).isPresent();
    }

    @Test
    void oneFilePerDateTheNameIsBuiltOnlyFromTheDate() {
        assertThat(SettlementIntegrity.fileName(DATE)).isEqualTo("settlement-2026-11-13.csv");
        assertThat(SettlementIntegrity.manifestName(DATE)).isEqualTo("settlement-2026-11-13.csv.sha256");
    }
}
