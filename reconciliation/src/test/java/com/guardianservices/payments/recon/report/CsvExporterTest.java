package com.guardianservices.payments.recon.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CsvExporterTest {

    private final CsvExporter exporter = new CsvExporter();

    private static BreakRow row(String e2e, String detail, String resolution) {
        return new BreakRow(UUID.fromString("018f0000-0000-7000-8000-000000000001"), UUID.randomUUID(), e2e,
                "AMOUNT_MISMATCH", 100L, 90L, "INR", "OPEN", detail, resolution, null, null,
                Instant.parse("2026-11-13T10:00:00Z"), Instant.parse("2026-11-13T10:00:00Z"));
    }

    @Test
    void writesAHeaderAndOneLinePerBreak() {
        String csv = exporter.toCsv(List.of(row("E-1", "ledger 100 vs 90", null), row("E-2", "x", null)));
        String[] lines = csv.split("\r\n");
        assertThat(lines).hasSize(3);
        assertThat(lines[0]).isEqualTo("breakId,endToEndId,type,status,ledgerAmountMinor,settlementAmountMinor,"
                + "currency,detail,resolution,resolvedBy,resolvedAt,createdAt");
        assertThat(lines[1]).startsWith("018f0000-0000-7000-8000-000000000001,E-1,AMOUNT_MISMATCH,OPEN,100,90,INR,");
        assertThat(lines[1]).contains("2026-11-13T10:00:00Z");
    }

    @Test
    void anEmptyRunStillHasTheHeader() {
        assertThat(exporter.toCsv(List.of())).isEqualTo(CsvExporter.HEADER + "\r\n");
    }

    @Test
    void quotesFieldsThatContainSeparatorsQuotesOrNewlines() {
        assertThat(CsvExporter.cell("a,b")).isEqualTo("\"a,b\"");
        assertThat(CsvExporter.cell("say \"hi\"")).isEqualTo("\"say \"\"hi\"\"\"");
        assertThat(CsvExporter.cell("line1\nline2")).isEqualTo("\"line1\nline2\"");
        assertThat(CsvExporter.cell("plain")).isEqualTo("plain");
        assertThat(CsvExporter.cell(null)).isEmpty();
        assertThat(CsvExporter.cell(42L)).isEqualTo("42");
    }

    @ParameterizedTest
    @ValueSource(strings = {"=1+1", "=cmd|' /C calc'!A0", "+SUM(A1)", "-2+3", "@SUM(1)", "\tTAB", "\rCR"})
    void formulaLikeTextIsNeutralisedSoASpreadsheetNeverEvaluatesIt(String hostile) {
        String cell = CsvExporter.cell(hostile);
        String content = cell.startsWith("\"") ? cell.substring(1) : cell;      // a cell with a CR/LF is also quoted
        assertThat(content).startsWith("'").doesNotStartWith("=").doesNotStartWith("+").doesNotStartWith("@");
        // and end to end, from a free-text resolution typed by a person
        String csv = exporter.toCsv(List.of(row("E-1", "d", hostile)));
        assertThat(csv).doesNotContain(",=").doesNotContain(",+").doesNotContain(",@");
    }

    @Test
    void aNegativeNumberIsNotMistakenForAFormulaButAHyphenatedReferenceIsTreatedAsText() {
        assertThat(CsvExporter.cell("-5")).startsWith("'");              // text starting with '-' is neutralised
        assertThat(CsvExporter.cell("E2E-1")).isEqualTo("E2E-1");        // only a LEADING character matters
    }
}
