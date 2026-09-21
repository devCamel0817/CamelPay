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

import java.util.Objects;
import java.util.UUID;

// 어느 계정에 어떤 확정 금액이 기록되었는지다. 판매자·Payment 범위는 분개가 고정한다.
@Entity
@Table(name = "ledger_entries")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class LedgerEntry implements Persistable<UUID> {
    @Id
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID journalId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 30)
    private LedgerAccount account;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 6)
    private EntrySide side;

    @Column(nullable = false, updatable = false)
    private long amount;

    static LedgerEntry of(UUID journalId, LedgerAccount account, EntrySide side, long amount) {
        if (amount <= 0) throw new IllegalArgumentException("Entry 금액은 0보다 커야 합니다: " + amount);
        var entry = new LedgerEntry();
        entry.id = UUID.randomUUID();
        entry.journalId = Objects.requireNonNull(journalId, "journalId");
        entry.account = Objects.requireNonNull(account, "account");
        entry.side = Objects.requireNonNull(side, "side");
        entry.amount = amount;
        return entry;
    }

    // 원장은 게시 전용이다. 항상 새 행으로 저장해 수정 경로가 생기지 않게 한다.
    @Override
    public boolean isNew() {
        return true;
    }
}
