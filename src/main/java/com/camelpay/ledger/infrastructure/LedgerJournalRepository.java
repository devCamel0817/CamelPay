package com.camelpay.ledger.infrastructure;

import com.camelpay.ledger.domain.LedgerJournal;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface LedgerJournalRepository extends JpaRepository<LedgerJournal, UUID> {
}
