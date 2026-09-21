package com.camelpay.ledger.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

// 균형 검증과 원자적 게시의 최소 단위다. Entry 하나를 독립적으로 게시하지 않는다.
@Entity
@Table(name = "ledger_journals")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class LedgerJournal implements Persistable<UUID> {
    @Id
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 20)
    private JournalSourceType sourceType;

    @Column(nullable = false, updatable = false)
    private UUID sourceId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 20)
    private PostingRole postingRole;

    @Column(nullable = false, updatable = false)
    private UUID merchantId;

    @Column(nullable = false, updatable = false)
    private UUID paymentId;

    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    // 외부 제공자가 사실을 확정한 시각이다.
    @Column(nullable = false, updatable = false)
    private Instant occurredAt;

    // 내부에 기록한 시각이다. 대사에서 둘을 구분해 사용한다.
    @Column(nullable = false, updatable = false)
    private Instant recordedAt;

    static LedgerJournal of(JournalSourceType sourceType, UUID sourceId, PostingRole postingRole,
                            UUID merchantId, UUID paymentId, String currency,
                            Instant occurredAt, Instant recordedAt) {
        var journal = new LedgerJournal();
        journal.id = UUID.randomUUID();
        journal.sourceType = Objects.requireNonNull(sourceType, "sourceType");
        journal.sourceId = Objects.requireNonNull(sourceId, "sourceId");
        journal.postingRole = Objects.requireNonNull(postingRole, "postingRole");
        journal.merchantId = Objects.requireNonNull(merchantId, "merchantId");
        journal.paymentId = Objects.requireNonNull(paymentId, "paymentId");
        if (!"KRW".equals(currency)) throw new IllegalArgumentException("KRW 분개만 지원합니다: " + currency);
        journal.currency = currency;
        journal.occurredAt = Objects.requireNonNull(occurredAt, "occurredAt");
        journal.recordedAt = Objects.requireNonNull(recordedAt, "recordedAt");
        return journal;
    }

    // 원장은 게시 전용이다. 항상 새 행으로 저장해 수정 경로가 생기지 않게 한다.
    @Override
    public boolean isNew() {
        return true;
    }
}
