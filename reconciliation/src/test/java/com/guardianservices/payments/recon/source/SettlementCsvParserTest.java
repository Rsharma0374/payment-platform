package com.guardianservices.payments.recon.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.guardianservices.payments.recon.matching.SettlementRow;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SettlementCsvParserTest {

    private static final String H = "endToEndId,amountMinor,currency,status\n";
    private final SettlementCsvParser parser = new SettlementCsvParser();

    private List<SettlementRow> parse(String csv) {
        return parser.parse(csv.getBytes(StandardCharsets.UTF_8));
    }

    private void rejects(String csv, String messagePart) {
        assertThatThrownBy(() -> parse(csv)).isInstanceOf(SettlementInputException.class)
                .hasMessageContaining(messagePart);
    }

    @Test
    void parsesWellFormedRowsWithTheirLineNumbers() {
        List<SettlementRow> rows = parse(H + "E2E-2026-000123,250000,INR,SETTLED\nE-2,1,USD,REJECTED\n");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).isEqualTo(new SettlementRow("E2E-2026-000123", 250000, "INR", "SETTLED", 2));
        assertThat(rows.get(1).line()).isEqualTo(3);
        assertThat(rows.get(0).isSettled()).isTrue();
        assertThat(rows.get(1).isSettled()).isFalse();
    }

    @Test
    void acceptsCrLfLineEndingsAndNoTrailingNewline() {
        assertThat(parse("endToEndId,amountMinor,currency,status\r\nA,5,INR,SETTLED\r\nB,6,INR,SETTLED")).hasSize(2);
        assertThat(parse(H + "A,5,INR,SETTLED")).hasSize(1);
    }

    @Test
    void aHeaderOnlyFileIsAnEmptyDay() {
        assertThat(parse(H)).isEmpty();
        assertThat(parse(H.trim())).isEmpty();
    }

    @Test
    void theHeaderMustBeExact() {
        rejects("", "Line 1");
        rejects("endToEndId,amountMinor,currency\nA,5,INR\n", "Line 1");
        rejects("EndToEndId,amountMinor,currency,status\n", "Line 1");
        rejects("﻿endToEndId,amountMinor,currency,status\n", "Line 1");      // a BOM is not tolerated
        rejects("A,5,INR,SETTLED\n", "Line 1");
    }

    @Test
    void aBadLineFailsTheWholeFileAndNamesTheLine() {
        rejects(H + "A,5,INR,SETTLED\nB,oops,INR,SETTLED\n", "Line 3");
        rejects(H + "A,5,INR\n", "Line 2: expected 4 fields");
        rejects(H + "A,5,INR,SETTLED,extra\n", "expected 4 fields");
        rejects(H + "A,5,INR,SETTLED\n\nB,6,INR,SETTLED\n", "Line 3");          // a blank line in the middle
    }

    @ParameterizedTest
    @ValueSource(strings = {"has space", "=cmd|' /C calc'!A0", "@SUM(1)", "a,b", "\"quoted\"", "",
            "123456789012345678901234567890123456", "emoji-😀", "semi;colon", "a'b"})
    void endToEndIdsAreStrictlyShaped(String e2e) {
        assertThatThrownBy(() -> parse(H + e2e + ",5,INR,SETTLED\n")).isInstanceOf(SettlementInputException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5", "5.5", "05", "1e3", "abc", "", " 5", "5 ", "1234567890123456789", "+5"})
    void amountsAreStrictlyPositiveIntegers(String amount) {
        assertThatThrownBy(() -> parse(H + "A," + amount + ",INR,SETTLED\n")).isInstanceOf(SettlementInputException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"inr", "IN", "INRR", "", "I1R", "In R"})
    void currenciesAreThreeUpperCaseLetters(String currency) {
        assertThatThrownBy(() -> parse(H + "A,5," + currency + ",SETTLED\n")).isInstanceOf(SettlementInputException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"settled", "S", "", "SET TLED", "SETTLED;", "THIS_STATUS_IS_FAR_TOO_LONG_TO_ACCEPT"})
    void statusesAreUpperCaseWords(String status) {
        assertThatThrownBy(() -> parse(H + "A,5,INR," + status + "\n")).isInstanceOf(SettlementInputException.class);
    }

    @Test
    void binaryContentIsRejectedBeforeAnyParsing() {
        byte[] withNul = (H + "A,5,INR,SETTLED\n").getBytes(StandardCharsets.UTF_8);
        withNul[withNul.length - 3] = 0;
        assertThatThrownBy(() -> parser.parse(withNul)).isInstanceOf(SettlementInputException.class)
                .hasMessageContaining("not a text CSV");
        byte[] control = (H + "A,5,INR,SETTLED\n").getBytes(StandardCharsets.UTF_8);
        control[control.length - 3] = 0x07;
        assertThatThrownBy(() -> parser.parse(control)).isInstanceOf(SettlementInputException.class);
        // a few bytes of a ZIP / PDF header
        assertThatThrownBy(() -> parser.parse(new byte[] {'P', 'K', 3, 4, 0, 0})).isInstanceOf(SettlementInputException.class);
    }

    @Test
    void invalidUtf8IsRejected() {
        byte[] bad = (H + "A,5,INR,SETTLED\n").getBytes(StandardCharsets.UTF_8);
        bad[H.length()] = (byte) 0xC3;                                          // a lone lead byte
        bad[H.length() + 1] = (byte) 0x28;
        assertThatThrownBy(() -> parser.parse(bad)).isInstanceOf(SettlementInputException.class)
                .hasMessageContaining("UTF-8");
    }

    @Test
    void nonAsciiTextIsNotMistakenForBinary() {
        // multi-byte UTF-8 (>= 0x80) must pass the control-byte sniff; it then fails on its own merits
        byte[] bytes = (H + "caf\u00e9,5,INR,SETTLED\n").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> parser.parse(bytes)).isInstanceOf(SettlementInputException.class)
                .hasMessageContaining("Line 2: invalid endToEndId");
        byte[] del = (H + "A,5,INR,SETTLED\n").getBytes(StandardCharsets.UTF_8);
        del[del.length - 3] = 0x7F;
        assertThatThrownBy(() -> parser.parse(del)).hasMessageContaining("not a text CSV");
    }

    @Test
    void theLargestAmountTheLedgerCanHoldRoundTrips() {
        assertThat(parse(H + "A,999999999999999999,INR,SETTLED\n").get(0).amountMinor()).isEqualTo(999_999_999_999_999_999L);
    }
}
