package com.camelpay.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Instant;

// 테스트가 시간을 제어한다. production Clock 빈보다 우선 주입되도록 @Primary를 둔다.
@TestConfiguration(proxyBeanMethods = false)
public class TestClockConfiguration {
    public static final Instant START = Instant.parse("2026-09-22T00:00:00Z");

    @Bean
    @Primary
    public MutableClock testClock() {
        return new MutableClock(START);
    }
}
