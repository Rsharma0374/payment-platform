package com.guardianservices.payments.recon.report;

import java.util.List;
import org.springframework.stereotype.Component;

/**
 * CSV export of a run's breaks (RFC 4180 quoting). Any cell that a spreadsheet could read as a formula is neutralised
 * (CSV injection): the text comes from files and from people, so it is untrusted.
 */
@Component
public class CsvExporter {

    static final String HEADER = "breakId,endToEndId,type,status,ledgerAmountMinor,settlementAmountMinor,currency,"
            + "detail,resolution,resolvedBy,resolvedAt,createdAt";

    public String toCsv(List<BreakRow> rows) {
        StringBuilder sb = new StringBuilder(HEADER).append("\r\n");
        for (BreakRow b : rows) {
            sb.append(cell(b.breakId())).append(',').append(cell(b.endToEndId())).append(',').append(cell(b.type()))
                    .append(',').append(cell(b.status())).append(',').append(cell(b.ledgerAmountMinor())).append(',')
                    .append(cell(b.settlementAmountMinor())).append(',').append(cell(b.currency())).append(',')
                    .append(cell(b.detail())).append(',').append(cell(b.resolution())).append(',')
                    .append(cell(b.resolvedBy())).append(',').append(cell(b.resolvedAt())).append(',')
                    .append(cell(b.createdAt())).append("\r\n");
        }
        return sb.toString();
    }

    static String cell(Object value) {
        if (value == null) {
            return "";
        }
        String s = value.toString();
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) {
            s = "'" + s;                                     // a leading quote makes spreadsheets treat it as text
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            s = "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }
}
