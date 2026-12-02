package com.guardianservices.payments.common.ids;

import com.github.f4b6a3.uuid.UuidCreator;
import java.util.UUID;

/** Identifier factory: UUID v7 (time-ordered) everywhere. */
public final class Ids {

    private Ids() {
    }

    public static UUID newId() {
        return UuidCreator.getTimeOrderedEpoch();
    }
}
