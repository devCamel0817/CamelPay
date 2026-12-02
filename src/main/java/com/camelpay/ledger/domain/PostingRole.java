package com.camelpay.ledger.domain;

// 같은 업무 소스가 여러 분개를 만들 때 구분하는 역할이다. 중복 게시 차단 키의 일부다.
public enum PostingRole {
    APPROVAL, CANCEL
}
