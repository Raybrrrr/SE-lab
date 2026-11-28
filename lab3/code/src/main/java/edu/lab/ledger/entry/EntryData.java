package edu.lab.ledger.entry;

import java.time.LocalDateTime;
import java.util.Map;

public record EntryData(Kind kind, SplitMode splitMode, String category, long amount, Long partyId,
                        LocalDateTime eventAt, String place, Long activityId, Map<Long, Long> shares) {
    public enum Kind {
        EXPENSE, PUBLIC_INCOME, FUND_EXPENSE
    }

    public enum SplitMode {
        EQUAL, SPECIFIED, NONE
    }

    public enum Status {
        PENDING, APPROVED, REJECTED, WITHDRAWN, VOIDED
    }

    public record Entry(long id, long ledgerId, long submitterId, Status status, int version,
                        Long settlementId, LocalDateTime createdAt) {
    }

    public record Draft(String kind, String splitMode, String category, String amount, Long partyId,
                        String eventAt, String place, Long activityId, java.util.List<Long> members,
                        Map<Long, String> specified) {
    }
}
