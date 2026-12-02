package com.guardianservices.payments.fraud.rules;

/** A rule that fired, and why. */
public record Hit(String type, Action action, String detail) {
}
