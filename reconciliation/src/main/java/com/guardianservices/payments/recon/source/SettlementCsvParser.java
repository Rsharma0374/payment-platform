package com.guardianservices.payments.recon.source;

import com.guardianservices.payments.recon.matching.SettlementRow;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Strict parser for {@code endToEndId,amountMinor,currency,status}. Content is sniffed first (valid UTF-8 text, no NUL
 * or control bytes) and then every line must conform: a bad line fails the whole file, because reconciling against a
 * partly-read file would invent breaks (SECURITY A4). No quoting is supported or needed for these fields.
 */
@Component
public class SettlementCsvParser {

    static final String HEADER = "endToEndId,amountMinor,currency,status";
    private static final Pattern END_TO_END = Pattern.compile("^[A-Za-z0-9._/-]{1,35}$");
    private static final Pattern AMOUNT = Pattern.compile("^[1-9][0-9]{0,17}$");
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern STATUS = Pattern.compile("^[A-Z_]{2,20}$");

    public List<SettlementRow> parse(byte[] content) {
        String text = decode(content);
        String[] lines = text.split("\r?\n", -1);
        if (lines.length == 0 || !HEADER.equals(lines[0])) {
            throw new SettlementInputException("Line 1 must be exactly: " + HEADER);
        }
        List<SettlementRow> rows = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() && i == lines.length - 1) {
                break;                                           // a single trailing newline is fine
            }
            rows.add(row(line, i + 1));
        }
        return List.copyOf(rows);
    }

    private static String decode(byte[] content) {
        for (byte raw : content) {
            int b = raw & 0xFF;                                  // unsigned: UTF-8 multi-byte characters are >= 0x80
            if (b == 0 || b == 0x7F || (b < 0x20 && b != '\n' && b != '\r')) {
                throw new SettlementInputException("The settlement file is not a text CSV (control byte found)");
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw new SettlementInputException("The settlement file is not valid UTF-8", e);
        }
    }

    private static SettlementRow row(String line, int number) {
        String[] f = line.split(",", -1);
        if (f.length != 4) {
            throw new SettlementInputException("Line " + number + ": expected 4 fields, found " + f.length);
        }
        if (!END_TO_END.matcher(f[0]).matches()) {
            throw new SettlementInputException("Line " + number + ": invalid endToEndId");
        }
        if (!AMOUNT.matcher(f[1]).matches()) {
            throw new SettlementInputException("Line " + number + ": amountMinor must be a positive integer");
        }
        if (!CURRENCY.matcher(f[2]).matches()) {
            throw new SettlementInputException("Line " + number + ": invalid currency");
        }
        if (!STATUS.matcher(f[3]).matches()) {
            throw new SettlementInputException("Line " + number + ": invalid status");
        }
        return new SettlementRow(f[0], Long.parseLong(f[1]), f[2], f[3], number);
    }
}
