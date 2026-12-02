package com.guardianservices.payments.recon.source;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** File naming and the SHA-256 manifest check shared by the filesystem and S3 sources. */
final class SettlementIntegrity {

    private static final Pattern DIGEST = Pattern.compile("^\\s*([0-9a-fA-F]{64})(?:\\s+\\*?\\S+)?\\s*$");

    private SettlementIntegrity() {
    }

    static String fileName(LocalDate date) {
        return "settlement-" + date + ".csv";            // built from a LocalDate only: no caller text in the path
    }

    static String manifestName(LocalDate date) {
        return fileName(date) + ".sha256";
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Verifies the file against its manifest ({@code sha256sum} format: a 64-hex digest, optionally followed by the
     * file name). A missing manifest is an error when one is required.
     */
    static void verify(String name, byte[] content, String manifest, boolean required) {
        if (manifest == null) {
            if (required) {
                throw new SettlementInputException("No checksum manifest (" + name + ".sha256) for " + name);
            }
            return;
        }
        Matcher m = DIGEST.matcher(manifest.strip());
        if (!m.matches()) {
            throw new SettlementInputException("The checksum manifest for " + name + " is not a sha256 digest");
        }
        byte[] expected = m.group(1).toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        byte[] actual = sha256(content).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new SettlementInputException("Checksum mismatch for " + name + ": the file does not match its manifest");
        }
    }
}
