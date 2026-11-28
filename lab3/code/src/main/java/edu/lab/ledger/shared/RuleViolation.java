package edu.lab.ledger.shared;

public final class RuleViolation extends RuntimeException {
    public RuleViolation(String message) {
        super(message);
    }

    public static void require(boolean condition, String message) {
        if (!condition) {
            throw new RuleViolation(message);
        }
    }
}
