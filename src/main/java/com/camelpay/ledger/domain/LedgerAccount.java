package com.camelpay.ledger.domain;

// 운영자 관점의 학습용 보조원장 계정이다. 법정 재무제표의 계정 체계를 주장하지 않는다.
public enum LedgerAccount {
    PG_CLEARING, CASH, MERCHANT_PENDING, MERCHANT_AVAILABLE, PAYOUT_RESERVED
}
