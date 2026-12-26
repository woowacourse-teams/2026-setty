package setty.platform.order.service;

import java.lang.reflect.Method;
import java.sql.SQLException;
import org.springframework.resilience.retry.MethodRetryPredicate;

/**
 * MySQL이 교착을 풀려고 트랜잭션을 되돌린 경우에만 다시 시도한다.
 * 잠금 대기 시간 초과도 같은 스프링 예외로 바뀌지만, 다시 시도하면 그만큼 더 기다리므로 오류 번호로 구분한다.
 */
public class DeadlockRetryPredicate implements MethodRetryPredicate {

    private static final int MYSQL_DEADLOCK = 1213;

    @Override
    public boolean shouldRetry(final Method method, final Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (cause instanceof final SQLException e && e.getErrorCode() == MYSQL_DEADLOCK) {
                return true;
            }
        }
        return false;
    }
}
