package net.domcraft.domcompany.storage;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLTransactionRollbackException;
import java.util.ArrayDeque;
import java.util.logging.Logger;
import org.bukkit.configuration.ConfigurationSection;

/**
 * 接続の置き場（domauction と同じ自前プール）と、トランザクションの入口。
 *
 * <p>3台が同じ行を取り合うので、行ロック（SELECT ... FOR UPDATE）を待たされたり、
 * デッドロックで負けたりすることがある。デッドロックとロック待ちの時間切れは
 * 最初からやり直せば済むので、{@link #tx} が5回まで自動でやり直す。
 *
 * <p>分離レベルは READ COMMITTED にする。この作りは行ロック（FOR UPDATE）で守っていて、
 * ロックを取ったあとは常に最新を読みたい。REPEATABLE READ のままだと、MariaDB 11.6 以降
 * （innodb_snapshot_isolation が既定で有効）では「先に普通に読んだ行を、他の台が書き換えてから
 * FOR UPDATE で読む」とエラー 1020（Record has changed since last read）になる。
 */
public final class Database {

    @FunctionalInterface
    public interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private static final int MAX_IDLE = 4;
    private static final int MAX_RETRY = 5;

    private final String url;
    private final String username;
    private final String password;
    private final Logger log;
    private final ArrayDeque<Connection> pool = new ArrayDeque<>();
    private volatile boolean closed;

    public Database(ConfigurationSection db, Logger log) {
        this.log = log;
        this.url = "jdbc:mysql://" + db.getString("host", "localhost") + ":" + db.getInt("port", 3306)
                + "/" + db.getString("database", "minecraft")
                + "?useSSL=" + db.getBoolean("useSSL", false)
                + "&allowPublicKeyRetrieval=" + db.getBoolean("allowPublicKeyRetrieval", true)
                + "&useUnicode=true"
                + "&characterEncoding=" + db.getString("characterEncoding", "UTF-8")
                + "&serverTimezone=" + db.getString("serverTimezone", "Asia/Tokyo");
        this.username = db.getString("username", "root");
        this.password = db.getString("password", "");
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            log.info("MySQL ドライバを明示ロードできませんでした。ServiceLoader に任せます。");
        }
    }

    /** 自動コミットで1回実行する（読むだけのとき）。 */
    public <T> T read(Work<T> work) throws SQLException {
        Connection c = borrow();
        boolean ok = false;
        try {
            c.setAutoCommit(true);
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            T result = work.run(c);
            ok = true;
            return result;
        } finally {
            release(c, ok);
        }
    }

    /**
     * 1トランザクションで実行する。例外（CompanyException を含む）はロールバックして投げ直す。
     * デッドロック・ロック待ちの時間切れのときだけ、最初からやり直す。
     */
    public <T> T tx(Work<T> work) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            Connection c = borrow();
            boolean ok = false;
            try {
                c.setAutoCommit(false);
                c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                T result = work.run(c);
                c.commit();
                ok = true;
                return result;
            } catch (SQLException e) {
                rollbackQuietly(c);
                ok = c.isValid(1);
                if (attempt < MAX_RETRY && isRetryable(e)) {
                    log.fine("トランザクションをやり直します（" + attempt + "回目）: " + e.getMessage());
                    continue;
                }
                throw e;
            } catch (RuntimeException e) {
                rollbackQuietly(c);
                ok = true;
                throw e;
            } finally {
                try {
                    if (!c.isClosed()) {
                        c.setAutoCommit(true);
                    }
                } catch (SQLException ignored) {
                    ok = false;
                }
                release(c, ok);
            }
        }
    }

    private static boolean isRetryable(SQLException e) {
        // 1213 = デッドロック、1205 = ロック待ちの時間切れ、1020 = 読んだあとに書き換えられた（MariaDB）
        return e instanceof SQLTransactionRollbackException
                || e.getErrorCode() == 1213 || e.getErrorCode() == 1205 || e.getErrorCode() == 1020
                || "40001".equals(e.getSQLState());
    }

    private Connection borrow() throws SQLException {
        synchronized (pool) {
            while (!pool.isEmpty()) {
                Connection conn = pool.pollLast();
                try {
                    if (conn.isValid(2)) {
                        return conn;
                    }
                    conn.close();
                } catch (SQLException ignored) {
                    // 壊れていた。開き直す
                }
            }
        }
        return DriverManager.getConnection(url, username, password);
    }

    private void release(Connection conn, boolean reusable) {
        if (conn == null) {
            return;
        }
        if (closed || !reusable) {
            closeQuietly(conn);
            return;
        }
        synchronized (pool) {
            if (pool.size() >= MAX_IDLE) {
                closeQuietly(conn);
                return;
            }
            pool.addLast(conn);
        }
    }

    public void close() {
        closed = true;
        synchronized (pool) {
            while (!pool.isEmpty()) {
                closeQuietly(pool.pollLast());
            }
        }
    }

    private static void rollbackQuietly(Connection c) {
        try {
            c.rollback();
        } catch (SQLException ignored) {
            // 接続ごと捨てる
        }
    }

    private static void closeQuietly(Connection c) {
        try {
            c.close();
        } catch (SQLException ignored) {
            // 閉じられなくても続ける
        }
    }
}
