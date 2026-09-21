package com.camelpay.infrastructure.scheduling;

import com.camelpay.payment.application.PaymentOperationWorker;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

// 실행 큐를 주기적으로 비운다. 전달 수단일 뿐이며 결제 성공 여부를 스스로 결정하지 않는다.
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "camelpay.operation-execution", name = "enabled", havingValue = "true")
class PaymentOperationScheduler {
    private final PaymentOperationWorker worker;

    PaymentOperationScheduler(PaymentOperationWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${camelpay.operation-execution.poll-interval}")
    void pollOnce() {
        worker.runOnce();
    }
}
