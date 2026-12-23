package culture.web;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class SyncRun {
    interface Connect { Connection open(Deadline deadline) throws Exception; }
    interface Collect { Batch load(Deadline deadline) throws Exception; }

    record Batch(LocalDate from, LocalDate to, List<FixtureInput.Row> rows) {}
    enum Status { COMMITTED, BUSY, FAILED, TIMED_OUT, UNKNOWN }
    record Result(UUID attempt, Status status, int rows, String reason) {}

    static final class Deadline {
        private final long end;
        Deadline(Duration duration) { end = System.nanoTime() + duration.toNanos(); }
        long millis() throws TimeoutException {
            if (Thread.currentThread().isInterrupted()) throw new TimeoutException("수집 취소");
            return remaining();
        }
        long remaining() throws TimeoutException {
            long value = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
            if (value <= 0) throw new TimeoutException("수집 시한 만료");
            return value;
        }
    }

    private static final Executor ABORT = command -> Thread.startVirtualThread(command);
    private final Connect connect;
    private final Clock clock;
    private final SnapshotWriter writer = new SnapshotWriter();

    SyncRun(Connect connect, Clock clock) {
        this.connect = connect;
        this.clock = clock;
    }

    Result run(String source, Duration limit, Collect collect) {
        long lock = lockId(source);
        UUID attempt = UUID.randomUUID();
        var deadline = new Deadline(limit);
        Connection connection = null;
        boolean locked = false;
        boolean transaction = false;
        boolean commitSent = false;
        boolean interrupted = false;
        Status status = Status.FAILED;
        String reason = null;
        int count = 0;
        try {
            connection = connect.open(deadline);
            network(connection, deadline, false);
            locked = advisory(connection, lock, true);
            if (!locked) return new Result(attempt, Status.BUSY, 0, null);
            Batch batch = load(collect, deadline);
            network(connection, deadline, false);
            connection.setAutoCommit(false);
            transaction = true;
            try (var sql = connection.prepareStatement("SELECT set_config('transaction_timeout', ?, true)")) {
                sql.setString(1, deadline.millis() + "ms");
                sql.execute();
            }
            if (batch.rows().isEmpty() && previouslyListed(connection, source, batch)) {
                throw new IllegalArgumentException("기존 공개 행이 있는 범위의 빈 응답");
            }
            writer.store(connection, source, attempt, clock.instant(), batch.from(), batch.to(), false, batch.rows());
            count = batch.rows().size();
            network(connection, deadline, false);
            deadline.millis();
            commitSent = true;
            connection.commit();
            transaction = false;
            status = Status.COMMITTED;
        } catch (Exception failure) {
            Throwable cause = failure;
            while (cause instanceof ExecutionException && cause.getCause() != null) cause = cause.getCause();
            interrupted = failure instanceof InterruptedException || Thread.currentThread().isInterrupted();
            status = commitSent ? Status.UNKNOWN
                : interrupted || cause instanceof TimeoutException || expired(deadline)
                    || cause instanceof SQLException sql && "25P04".equals(sql.getSQLState())
                    ? Status.TIMED_OUT : Status.FAILED;
            reason = cause.getClass().getSimpleName();
            if ((cause.getClass() == IllegalArgumentException.class || cause.getClass() == IllegalStateException.class)
                && cause.getMessage() != null && cause.getMessage().matches("[가-힣a-zA-Z0-9 ·()]+")) {
                reason = cause.getMessage();
            }
        } finally {
            if (interrupted) Thread.interrupted();
            cleanup(connection, lock, locked, transaction, status == Status.UNKNOWN);
        }
        if (status == Status.UNKNOWN && receipt(source, attempt)) status = Status.COMMITTED;
        if (interrupted) Thread.currentThread().interrupt();
        return new Result(attempt, status, status == Status.COMMITTED ? count : 0,
            status == Status.COMMITTED ? null : reason);
    }

    private static Batch load(Collect collect, Deadline deadline) throws Exception {
        var pool = Executors.newVirtualThreadPerTaskExecutor();
        var future = pool.submit(() -> collect.load(deadline));
        try {
            var batch = future.get(deadline.millis(), TimeUnit.MILLISECONDS);
            deadline.millis();
            return batch;
        } finally {
            future.cancel(true);
            pool.shutdown();
        }
    }

    private boolean receipt(String source, UUID attempt) {
        var deadline = new Deadline(Duration.ofSeconds(5));
        try (var fresh = connect.open(deadline)) {
            network(fresh, deadline, false);
            fresh.setReadOnly(true);
            return writer.hasReceipt(fresh, source, attempt);
        } catch (Exception failure) {
            return false;
        }
    }

    private static void cleanup(Connection connection, long lock, boolean locked, boolean transaction, boolean broken) {
        if (connection == null) return;
        var limit = new Deadline(Duration.ofSeconds(5));
        try {
            if (!broken && transaction) {
                network(connection, limit, true);
                connection.rollback();
            }
            if (!broken && locked) {
                network(connection, limit, true);
                if (!advisory(connection, lock, false)) throw new SQLException("잠금 해제 실패");
            }
            network(connection, limit, true);
            connection.close();
        } catch (Exception failure) {
            ABORT.execute(() -> {
                try { connection.abort(ABORT); }
                catch (SQLException ignored) { }
            });
        }
    }

    static long lockId(String source) {
        return switch (source) {
            case "seoul" -> 2026122201L;
            case "kopis" -> 2026122202L;
            default -> throw new IllegalArgumentException("지원하지 않는 출처");
        };
    }

    static boolean advisory(Connection connection, long lock, boolean acquire) throws SQLException {
        try (var query = connection.prepareStatement(acquire
            ? "SELECT pg_try_advisory_lock(?)" : "SELECT pg_advisory_unlock(?)")) {
            query.setLong(1, lock);
            try (var row = query.executeQuery()) {
                return row.next() && row.getBoolean(1);
            }
        }
    }

    private static boolean previouslyListed(Connection connection, String source, Batch batch) throws SQLException {
        var sql = "SELECT 1 FROM culture_event WHERE source = ? AND listed"
            + (batch.from() == null ? "" : " AND end_date >= ? AND start_date <= ?") + " LIMIT 1";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, source);
            if (batch.from() != null) {
                query.setObject(2, batch.from());
                query.setObject(3, batch.to());
            }
            try (var row = query.executeQuery()) { return row.next(); }
        }
    }

    private static void network(Connection connection, Deadline limit, boolean cleanup) throws Exception {
        long remaining = cleanup ? limit.remaining() : limit.millis();
        connection.setNetworkTimeout(ABORT, (int) Math.min(5000, remaining));
    }

    private static boolean expired(Deadline deadline) {
        try {
            deadline.millis();
            return false;
        } catch (TimeoutException ignored) {
            return true;
        }
    }
}
