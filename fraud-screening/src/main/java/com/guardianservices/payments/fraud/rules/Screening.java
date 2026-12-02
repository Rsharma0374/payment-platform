package com.guardianservices.payments.fraud.rules;

import java.util.List;

/** The outcome of running the rules over one transfer. */
public record Screening(Verdict verdict, List<Hit> hits) {

    public enum Verdict { APPROVED, HELD, REJECTED }

    /** The hit that decided a REJECTED or HELD verdict (the first by priority), or null when approved. */
    public Hit decidingHit() {
        Action wanted = verdict == Verdict.REJECTED ? Action.REJECT : Action.HOLD;
        return hits.stream().filter(h -> h.action() == wanted).findFirst().orElse(null);
    }
}
