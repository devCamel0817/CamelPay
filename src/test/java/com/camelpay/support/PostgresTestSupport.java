package com.camelpay.support;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 실제 PostgreSQL의 제약과 잠금을 검증할 때 공통으로 쓰는 단언이다.
public final class PostgresTestSupport {
    private PostgresTestSupport() {
    }

    // 예외 타입만 확인하면 다른 제약이 대신 막아도 통과한다. 실제로 위반한 제약 이름까지 확인한다.
    public static void assertViolates(String constraint, ThrowingCallable statement) {
        assertThatThrownBy(statement)
                .isInstanceOf(DataIntegrityViolationException.class)
                .rootCause()
                .hasMessageContaining("\"" + constraint + "\"");
    }

    // 실행 순서를 sleep으로 가정하지 않는다. 다른 세션에 막힌 DB 세션이 실제로 생길 때까지 상태를 확인한다.
    public static boolean awaitBlockedSessions(JdbcTemplate jdbc, long expected) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var blocked = jdbc.queryForObject("""
                    select count(*) from pg_stat_activity
                    where datname = current_database() and cardinality(pg_blocking_pids(pid)) > 0
                    """, Long.class);
            if (blocked == expected) return true;
            TimeUnit.MILLISECONDS.sleep(20);
        }
        return false;
    }

    public static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("latch timeout");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }
}
