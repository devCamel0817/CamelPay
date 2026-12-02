package com.camelpay.ledger.application;

import com.camelpay.ledger.domain.JournalPosting;
import com.camelpay.ledger.infrastructure.LedgerEntryRepository;
import com.camelpay.ledger.infrastructure.LedgerJournalRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;

@Service
public class LedgerPostingService {
    private final LedgerJournalRepository journals;
    private final LedgerEntryRepository entries;
    private final Clock clock;

    LedgerPostingService(LedgerJournalRepository journals, LedgerEntryRepository entries, Clock clock) {
        this.journals = journals;
        this.entries = entries;
        this.clock = clock;
    }

    /**
     * 승인 성공 분개를 게시한다.
     *
     * <p>{@code MANDATORY}로 호출자의 확정 트랜잭션에 반드시 참여한다. 새 트랜잭션으로 분리하면
     * 원장 게시가 성공한 뒤 결제 확정이 롤백되어 금액과 원장이 어긋날 수 있다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void postPaymentApproval(PaymentPosting posting) {
        save(JournalPosting.paymentApproval(posting.transactionId(), posting.merchantId(),
                posting.paymentId(), posting.amount(), posting.currency(),
                posting.occurredAt(), clock.instant()));
    }

    // 취소 성공 분개다. 승인과 같은 이유로 호출자의 확정 트랜잭션에 반드시 참여한다.
    @Transactional(propagation = Propagation.MANDATORY)
    public void postPaymentCancel(PaymentPosting posting) {
        save(JournalPosting.paymentCancel(posting.transactionId(), posting.merchantId(),
                posting.paymentId(), posting.amount(), posting.currency(),
                posting.occurredAt(), clock.instant()));
    }

    private void save(JournalPosting journalPosting) {
        journals.save(journalPosting.journal());
        entries.saveAll(journalPosting.entries());
    }
}
