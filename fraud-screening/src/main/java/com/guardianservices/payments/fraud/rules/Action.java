package com.guardianservices.payments.fraud.rules;

/** What a fired rule asks for. Strength orders them: the strongest fired action decides. */
public enum Action {
    APPROVE(0), HOLD(1), REJECT(2);

    private final int strength;

    Action(int strength) {
        this.strength = strength;
    }

    public int strength() {
        return strength;
    }
}
