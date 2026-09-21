package com.camelpay.ledger.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 한 번에 게시할 분개와 Entry 묶음이다. 게시 규칙과 균형 검증을 도메인에서 먼저 보장하고,
 * DB의 지연 검증 트리거가 커밋 시점에 다시 확인한다.
 */
public final class JournalPosting {
    private final LedgerJournal journal;
    private final List<LedgerEntry> entries;

    private JournalPosting(LedgerJournal journal, List<LedgerEntry> entries) {
        requireBalanced(entries);
        this.journal = journal;
        this.entries = List.copyOf(entries);
    }

    // 승인 성공: 차변 PG_CLEARING / 대변 MERCHANT_PENDING. PG에서 받을 금액과 판매자에게 줄 의무가 함께 생긴다.
    public static JournalPosting paymentApproval(UUID transactionId, UUID merchantId, UUID paymentId,
                                                 long amount, String currency,
                                                 Instant occurredAt, Instant recordedAt) {
        var journal = LedgerJournal.of(JournalSourceType.PAYMENT, transactionId, PostingRole.APPROVAL,
                merchantId, paymentId, currency, occurredAt, recordedAt);
        return new JournalPosting(journal, List.of(
                LedgerEntry.of(journal.getId(), LedgerAccount.PG_CLEARING, EntrySide.DEBIT, amount),
                LedgerEntry.of(journal.getId(), LedgerAccount.MERCHANT_PENDING, EntrySide.CREDIT, amount)));
    }

    public LedgerJournal journal() {
        return journal;
    }

    // 내부 목록을 그대로 내보내지 않는다.
    public List<LedgerEntry> entries() {
        return entries;
    }

    private static void requireBalanced(List<LedgerEntry> entries) {
        if (entries.size() < 2) {
            throw new IllegalArgumentException("분개에는 Entry가 최소 두 개 필요합니다: " + entries.size());
        }
        var debit = 0L;
        var credit = 0L;
        for (var entry : entries) {
            if (entry.getSide() == EntrySide.DEBIT) debit = Math.addExact(debit, entry.getAmount());
            else credit = Math.addExact(credit, entry.getAmount());
        }
        if (debit != credit) {
            throw new IllegalArgumentException("분개의 차변과 대변 합계가 다릅니다: 차변=" + debit + ", 대변=" + credit);
        }
    }
}
