package lab.optimisticlock;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class DbSession implements AutoCloseable {
    enum SnapshotIsolation { ON, OFF }

    @FunctionalInterface
    interface SqlFunction<T> {
        T apply(Connection connection) throws SQLException;
    }

    private static final String URL =
            "jdbc:mariadb://127.0.0.1:3307/lab?connectTimeout=3000&socketTimeout=4000";
    static final int STEP_SECONDS = 5;

    private final String label;
    private final Connection connection;
    private final ExecutorService worker;
    private boolean abortRequired;

    private DbSession(String label, Connection connection) {
        this.label = label;
        this.connection = connection;
        this.worker = Executors.newSingleThreadExecutor(task -> new Thread(task, "db-" + label));
    }

    @FunctionalInterface
    private interface Cleanup extends AutoCloseable {
        @Override
        void close() throws SQLException;
    }

    static Connection connect() throws SQLException {
        return DriverManager.getConnection(URL, "lab", "lab");
    }

    static DbSession open(String label, SnapshotIsolation mode) throws SQLException {
        return open(label, mode, connect());
    }

    static DbSession open(String label, SnapshotIsolation mode, Connection connection) throws SQLException {
        try {
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try (var statement = connection.createStatement()) {
                statement.execute("SET SESSION innodb_snapshot_isolation = " + mode.name());
                statement.execute("SET SESSION innodb_lock_wait_timeout = 2");
            }
            connection.setAutoCommit(false);
            return new DbSession(label, connection);
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                connection.close();
            } catch (SQLException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    <T> T step(String description, SqlFunction<T> work) throws SQLException {
        if (abortRequired || worker.isShutdown()) {
            throw new IllegalStateException(label + " is no longer usable");
        }
        var future = worker.submit(() -> work.apply(connection));
        try {
            T result = future.get(STEP_SECONDS, TimeUnit.SECONDS);
            log(description, result);
            return result;
        } catch (TimeoutException e) {
            abortRequired = true;
            log(description, "시간 초과");
            throw new SQLTimeoutException(label + " timed out after " + STEP_SECONDS + "s: " + description, e);
        } catch (InterruptedException e) {
            abortRequired = true;
            Thread.currentThread().interrupt();
            throw new SQLException(label + " interrupted: " + description, e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            log(description, cause instanceof SQLException sql
                    ? "SQL 오류 " + sql.getErrorCode() + ": " + sql.getMessage() : cause);
            if (cause instanceof SQLException sql) throw sql;
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new SQLException(label + " failed: " + description, cause);
        }
    }

    private void log(String description, Object result) {
        System.out.println("[" + label + "] " + description + (result == null ? "" : " → " + result));
    }

    void commit() throws SQLException {
        step("커밋", c -> {
            c.commit();
            return null;
        });
    }

    void rollback() throws SQLException {
        step("롤백", c -> {
            c.rollback();
            return null;
        });
    }

    @Override
    public void close() throws SQLException {
        if (worker.isShutdown()) return;
        try (Cleanup stopWorker = this::stopWorker;
             Cleanup abortConnection = this::abortUnlessClosedCleanly) {
            if (!abortRequired) {
                step("닫기", c -> {
                    try (c) {
                        c.rollback();
                    }
                    return null;
                });
            }
        }
    }

    private void abortUnlessClosedCleanly() throws SQLException {
        if (abortRequired || !connection.isClosed()) connection.abort(Runnable::run);
    }

    private void stopWorker() throws SQLException {
        worker.shutdownNow();
        try {
            if (!worker.awaitTermination(STEP_SECONDS, TimeUnit.SECONDS)) {
                throw new SQLTimeoutException(label + " worker did not terminate");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException(label + " interrupted during shutdown", e);
        }
    }
}
