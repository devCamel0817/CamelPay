package com.camelpay.payment.application;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 작업 실행 설정이다.
 *
 * @param enabled 스케줄러 사용 여부. 테스트는 이를 끄고 작업자를 한 회씩 직접 실행한다.
 * @param pollInterval 폴링 주기
 * @param leaseDuration lease 유효 시간. 만료되면 다른 작업자가 같은 작업을 이어받는다.
 * @param batchSize 한 번의 폴링에서 순차 처리할 최대 건수
 */
@ConfigurationProperties(prefix = "camelpay.operation-execution")
public record OperationExecutionProperties(boolean enabled, Duration pollInterval,
                                           Duration leaseDuration, int batchSize) {
    public OperationExecutionProperties {
        if (pollInterval == null) pollInterval = Duration.ofSeconds(1);
        if (leaseDuration == null) leaseDuration = Duration.ofSeconds(30);
        if (batchSize <= 0) batchSize = 20;
    }
}
