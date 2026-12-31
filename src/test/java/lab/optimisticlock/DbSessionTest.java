package lab.optimisticlock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.TimeoutException;

import static lab.optimisticlock.DbSession.SnapshotIsolation.OFF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(20)
class DbSessionTest {
    @Test
    void propagatesOriginalSQLException() throws SQLException {
        try (var session = DbSession.open("failure", OFF)) {
            var original = new SQLException("test error", "HY000", 1020);
            var thrown = assertThrows(SQLException.class, () ->
                    session.step("fail", c -> { throw original; }));
            assertSame(original, thrown);
        }
    }

    @Test
    void rollsBackAndClosesOnTheWorkerBeforeStoppingIt() throws Exception {
        var calls = new ArrayList<String>();
        var threads = new ArrayList<Thread>();
        Thread worker;
        try (var connection = DbSession.connect()) {
            var tracked = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "commit", "rollback", "close" -> {
                                calls.add(method.getName());
                                threads.add(Thread.currentThread());
                            }
                        }
                        try {
                            return method.invoke(connection, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            try (var session = DbSession.open("normal", OFF, tracked)) {
                worker = session.step("check session", c -> {
                    assertThat(c.getAutoCommit()).isFalse();
                    assertThat(c.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
                    return Thread.currentThread();
                });
                session.commit();
                session.rollback();
            }
            assertThat(worker).isNotSameAs(Thread.currentThread());
            assertThat(calls).containsExactly("commit", "rollback", "rollback", "close");
            assertThat(threads).containsOnly(worker);
            assertClosed(connection, worker);
        }
    }

    @Test
    void closesConnectionIfSessionConfigurationFails() {
        var calls = new ArrayList<String>();
        var failure = new SQLException("cannot configure isolation");
        var connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    calls.add(method.getName());
                    if (method.getName().equals("close")) return null;
                    throw failure;
                });

        var thrown = assertThrows(SQLException.class, () -> DbSession.open("setup", OFF, connection));
        assertSame(failure, thrown);
        assertThat(calls).containsExactly("setTransactionIsolation", "close");
    }

    @Test
    void timeoutIdentifiesStepAndAbortsBlockedJdbcRead() throws Exception {
        int longerThanStep = DbSession.STEP_SECONDS * 3;
        try (var holder = DbSession.open("holder", OFF)) {
            int acquired = holder.step("take named lock", c -> getLock(c, 0));
            assertThat(acquired).isOne();

            Thread worker;
            Connection connection;
            long closeStarted;
            try (var waiter = DbSession.open("waiter", OFF)) {
                worker = waiter.step("get worker", c -> Thread.currentThread());
                connection = waiter.step("extend socket timeout", c -> {
                    c.setNetworkTimeout(Runnable::run, longerThanStep * 1_000);
                    return c;
                });
                var timeout = assertThrows(SQLTimeoutException.class, () ->
                        waiter.step("wait for named lock", c -> getLock(c, longerThanStep)));
                assertThat(timeout.getMessage()).contains("waiter", "wait for named lock");
                assertThat(timeout.getCause()).isInstanceOf(TimeoutException.class);
                assertThrows(IllegalStateException.class, waiter::commit);
                closeStarted = System.nanoTime();
            }
            assertThat(Duration.ofNanos(System.nanoTime() - closeStarted))
                    .as("잠금이 풀리기 전에 abort()가 대기를 끊는 시간")
                    .isLessThan(Duration.ofSeconds(2));
            assertClosed(connection, worker);
        }
    }

    @Test
    void closeKeepsFirstFailureAndStopsWorkerWhenEveryCleanupFails() throws Exception {
        var rollbackFailure = new SQLException("rollback failed");
        var closeFailure = new SQLException("close failed");
        var abortFailure = new SQLException("abort failed");
        try (var connection = DbSession.connect()) {
            var failing = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "rollback" -> throw rollbackFailure;
                            case "close" -> throw closeFailure;
                            case "abort" -> throw abortFailure;
                        }
                        try {
                            return method.invoke(connection, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            var session = DbSession.open("cleanup", OFF, failing);
            Thread worker = session.step("get worker", c -> Thread.currentThread());

            var thrown = assertThrows(SQLException.class, session::close);

            assertSame(rollbackFailure, thrown);
            assertThat(thrown.getSuppressed()).containsExactly(closeFailure, abortFailure);
            worker.join(1_000);
            assertThat(worker.isAlive()).isFalse();
        }
    }

    private int getLock(Connection c, int seconds) throws SQLException {
        try (var statement = c.prepareStatement("SELECT GET_LOCK('optimistic-lock-lab-test', ?)")) {
            statement.setInt(1, seconds);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private void assertClosed(Connection connection, Thread worker) throws Exception {
        assertThat(connection.isClosed()).isTrue();
        worker.join(1_000);
        assertThat(worker.isAlive()).isFalse();
    }
}
