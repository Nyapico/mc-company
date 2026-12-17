package net.domcraft.domcompany.storage;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 第2段以降の表と、companies に足した列。
 *
 * <p>列の追加は information_schema を見てから ALTER する（MySQL 8 には ADD COLUMN IF NOT EXISTS が無い）。
 */
public final class Schema {

    /** 第2段以降で増えた表の名前（接頭辞なし）。自己試験の後片付けにも使う。 */
    public static final List<String> TABLES = List.of(
            "vault_pages", "vault_locks", "vault_log", "activity", "payroll", "salaries", "payslips",
            "buyback", "shop", "sales", "chat", "shares", "share_offers", "dividends", "meetings",
            "meeting_rights", "orders", "trades", "prices", "reports", "tobs", "tob_tenders",
            "deposits", "loans", "loan_requests", "officer_bans", "vault_claims", "payouts", "meta", "leases", "lease_blocks", "town_payouts");

    private Schema() {
    }

    static void create(CompanyStorage st, Connection c) throws SQLException {
        String p = st.prefix;
        String tail = ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";
        String money = " DECIMAL(20,2) NOT NULL DEFAULT 0";
        try (Statement s = c.createStatement()) {
            // ---- 第2段: 倉庫・給与・買い取り・ショップ・チャット
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "vault_pages (company_id BIGINT NOT NULL, page INT NOT NULL,"
                    + " data LONGBLOB NULL, rev BIGINT NOT NULL DEFAULT 0, name VARCHAR(32) NULL,"
                    + " view_role VARCHAR(16) NOT NULL DEFAULT 'TRAINEE', put_role VARCHAR(16) NOT NULL DEFAULT 'TRAINEE',"
                    + " take_role VARCHAR(16) NOT NULL DEFAULT 'EXECUTIVE', PRIMARY KEY(company_id, page)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "vault_locks (company_id BIGINT NOT NULL, page INT NOT NULL,"
                    + " holder CHAR(36) NOT NULL, token CHAR(36) NULL, server VARCHAR(32) NOT NULL, expires_at BIGINT NOT NULL,"
                    + " PRIMARY KEY(company_id, page)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "vault_log (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, page INT NOT NULL, at BIGINT NOT NULL, uuid CHAR(36) NULL,"
                    + " action VARCHAR(8) NOT NULL, item VARCHAR(100) NOT NULL, amount INT NOT NULL,"
                    + " INDEX(company_id, id)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "vault_claims (company_id BIGINT PRIMARY KEY, uuid CHAR(36) NOT NULL,"
                    + " at BIGINT NOT NULL, INDEX(uuid)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "activity (uuid CHAR(36) NOT NULL, day CHAR(10) NOT NULL,"
                    + " minutes INT NOT NULL DEFAULT 0, PRIMARY KEY(uuid, day)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "payroll (company_id BIGINT PRIMARY KEY,"
                    + " cycle VARCHAR(8) NOT NULL DEFAULT 'WEEKLY', next_run_at BIGINT NULL,"
                    + " min_minutes INT NOT NULL DEFAULT 0, enabled TINYINT NOT NULL DEFAULT 0" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "salaries (company_id BIGINT NOT NULL, target VARCHAR(48) NOT NULL,"
                    + " amount" + money + ", PRIMARY KEY(company_id, target)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "payslips (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, uuid CHAR(36) NOT NULL, period VARCHAR(40) NOT NULL, at BIGINT NOT NULL,"
                    + " amount" + money + ", status VARCHAR(16) NOT NULL, note VARCHAR(100) NULL,"
                    + " INDEX(uuid, id), INDEX(company_id, id)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "buyback (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, item LONGBLOB NOT NULL, label VARCHAR(64) NOT NULL,"
                    + " price" + money + ", quota INT NOT NULL DEFAULT 0, used INT NOT NULL DEFAULT 0,"
                    + " period_start BIGINT NOT NULL DEFAULT 0, page INT NOT NULL DEFAULT 1, INDEX(company_id)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "shop (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, item LONGBLOB NOT NULL, label VARCHAR(64) NOT NULL,"
                    + " price" + money + ", stock INT NOT NULL DEFAULT 0, INDEX(company_id)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "sales (company_id BIGINT NOT NULL, day CHAR(10) NOT NULL,"
                    + " amount" + money + ", PRIMARY KEY(company_id, day)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "chat (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, at BIGINT NOT NULL, uuid CHAR(36) NOT NULL, name VARCHAR(16) NOT NULL,"
                    + " text VARCHAR(256) NOT NULL, INDEX(at)" + tail);

            // ---- 第3段: 株・総会
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "shares (company_id BIGINT NOT NULL, holder VARCHAR(48) NOT NULL,"
                    + " amount BIGINT NOT NULL DEFAULT 0, PRIMARY KEY(company_id, holder), INDEX(holder)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "share_offers (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, seller VARCHAR(48) NOT NULL, buyer VARCHAR(48) NOT NULL,"
                    + " amount BIGINT NOT NULL, price" + money + ", escrow" + money + ", status VARCHAR(16) NOT NULL,"
                    + " created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, INDEX(company_id), INDEX(status)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "dividends (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, at BIGINT NOT NULL, per_share DECIMAL(24,6) NOT NULL,"
                    + " total" + money + ", shares BIGINT NOT NULL, INDEX(company_id, id)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "meetings (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, kind VARCHAR(24) NOT NULL, payload VARCHAR(200) NOT NULL DEFAULT '',"
                    + " special TINYINT NOT NULL, proposer VARCHAR(48) NOT NULL, start_at BIGINT NOT NULL, end_at BIGINT NOT NULL,"
                    + " status VARCHAR(16) NOT NULL, yes BIGINT NOT NULL DEFAULT 0, no BIGINT NOT NULL DEFAULT 0,"
                    + " rights BIGINT NOT NULL DEFAULT 0, note VARCHAR(255) NULL, INDEX(status, end_at), INDEX(company_id)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "meeting_rights (meeting_id BIGINT NOT NULL, holder VARCHAR(48) NOT NULL,"
                    + " shares BIGINT NOT NULL, vote CHAR(1) NULL, PRIMARY KEY(meeting_id, holder)" + tail);

            // ---- 第4段: 取引所・決算・TOB・金融
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "orders (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, holder VARCHAR(48) NOT NULL, side VARCHAR(4) NOT NULL,"
                    + " price DECIMAL(20,2) NULL, qty BIGINT NOT NULL, remaining BIGINT NOT NULL, escrow" + money + ","
                    + " status VARCHAR(12) NOT NULL, created_at BIGINT NOT NULL,"
                    + " INDEX(company_id, status, side), INDEX(holder, status)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "trades (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, at BIGINT NOT NULL, price" + money + ", qty BIGINT NOT NULL,"
                    + " buyer VARCHAR(48) NOT NULL, seller VARCHAR(48) NOT NULL, INDEX(company_id, id)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "prices (company_id BIGINT NOT NULL, day CHAR(10) NOT NULL,"
                    + " open" + money + ", high" + money + ", low" + money + ", close" + money + ","
                    + " volume BIGINT NOT NULL DEFAULT 0, PRIMARY KEY(company_id, day)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "reports (company_id BIGINT NOT NULL, period_end BIGINT NOT NULL,"
                    + " income" + money + ", expense" + money + ", net DECIMAL(20,2) NOT NULL DEFAULT 0, balance" + money + ","
                    + " dividends" + money + ", members INT NOT NULL DEFAULT 0, PRIMARY KEY(company_id, period_end)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "tobs (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " company_id BIGINT NOT NULL, buyer VARCHAR(48) NOT NULL, price" + money + ","
                    + " max_shares BIGINT NOT NULL, escrow" + money + ", start_at BIGINT NOT NULL, end_at BIGINT NOT NULL,"
                    + " status VARCHAR(12) NOT NULL, INDEX(status, end_at)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "tob_tenders (tob_id BIGINT NOT NULL, holder VARCHAR(48) NOT NULL,"
                    + " amount BIGINT NOT NULL, PRIMARY KEY(tob_id, holder)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "deposits (company_id BIGINT NOT NULL, uuid CHAR(36) NOT NULL,"
                    + " principal" + money + ", PRIMARY KEY(company_id, uuid), INDEX(uuid)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "loans (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " lender BIGINT NOT NULL, borrower VARCHAR(48) NOT NULL, principal" + money + ","
                    + " rate DECIMAL(8,4) NOT NULL, weeks INT NOT NULL, installment" + money + ", remaining" + money + ","
                    + " next_due_at BIGINT NULL, paid_count INT NOT NULL DEFAULT 0, missed INT NOT NULL DEFAULT 0,"
                    + " total_missed INT NOT NULL DEFAULT 0, status VARCHAR(12) NOT NULL, created_at BIGINT NOT NULL,"
                    + " INDEX(status, next_due_at), INDEX(borrower), INDEX(lender)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "loan_requests (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " bank_id BIGINT NOT NULL, borrower VARCHAR(64) NOT NULL, principal" + money + ","
                    + " mode VARCHAR(16) NOT NULL, interval_days INT NOT NULL, periods INT NULL, status VARCHAR(12) NOT NULL,"
                    + " created_at BIGINT NOT NULL, loan_id BIGINT NULL, INDEX(bank_id, status), INDEX(borrower, status)" + tail);
            // ---- 支払いの受け取り待ち（本人がいる台で Vault に入れる）
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "payouts (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " uuid CHAR(36) NOT NULL, amount" + money + ", memo VARCHAR(160) NOT NULL, company_id BIGINT NOT NULL DEFAULT 0,"
                    + " refund TINYINT NOT NULL DEFAULT 0, created_at BIGINT NOT NULL, delivered_at BIGINT NULL,"
                    + " INDEX(uuid, delivered_at)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "meta (k VARCHAR(32) PRIMARY KEY, v VARCHAR(255) NOT NULL" + tail);
            // ---- 会社の土地（0.8.0）。lease_blocks は1区画に生きた契約を1つだけにするための一意キー
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "leases (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                    + " town_uuid CHAR(36) NOT NULL, town_name VARCHAR(64) NOT NULL, world VARCHAR(64) NOT NULL, x INT NOT NULL, z INT NOT NULL,"
                    + " offered_by CHAR(36) NOT NULL, weekly_rent" + money + ", company_id BIGINT NULL, status VARCHAR(16) NOT NULL,"
                    + " created_at BIGINT NOT NULL, started_at BIGINT NULL, paid_until BIGINT NULL, notice_at BIGINT NULL, ends_at BIGINT NULL,"
                    + " missed INT NOT NULL DEFAULT 0, next_try_at BIGINT NULL,"
                    + " INDEX(status, paid_until), INDEX(company_id, status), INDEX(town_uuid, status)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "lease_blocks (world VARCHAR(64) NOT NULL, x INT NOT NULL, z INT NOT NULL,"
                    + " lease_id BIGINT NOT NULL, PRIMARY KEY(world, x, z), INDEX(lease_id)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "town_payouts (id BIGINT AUTO_INCREMENT PRIMARY KEY, lease_id BIGINT NOT NULL,"
                    + " town_uuid CHAR(36) NOT NULL, amount" + money + ", memo VARCHAR(100) NULL, created_at BIGINT NOT NULL,"
                    + " claimed_at BIGINT NULL, claimed_by VARCHAR(32) NULL, done_at BIGINT NULL, result VARCHAR(64) NULL,"
                    + " INDEX(done_at, claimed_at)" + tail);
            s.execute("CREATE TABLE IF NOT EXISTS " + p + "officer_bans (uuid CHAR(36) PRIMARY KEY, until BIGINT NOT NULL,"
                    + " reason VARCHAR(255) NULL" + tail);
        }

        Map<String, String> cols = new LinkedHashMap<>();
        cols.put("shares_issued", "BIGINT NOT NULL DEFAULT 0");
        cols.put("shares_authorized", "BIGINT NOT NULL DEFAULT 0");
        cols.put("listed", "TINYINT NOT NULL DEFAULT 0");
        cols.put("listed_at", "BIGINT NULL");
        cols.put("listing_requested_at", "BIGINT NULL");
        cols.put("delist_warn_since", "BIGINT NULL");
        cols.put("base_price", "DECIMAL(20,2) NULL");
        cols.put("deposit_rate", "DECIMAL(8,4) NOT NULL DEFAULT 0");
        cols.put("next_interest_at", "BIGINT NULL");
        cols.put("payroll_streak", "INT NOT NULL DEFAULT 0");
        cols.put("next_report_at", "BIGINT NULL");
        for (Map.Entry<String, String> e : cols.entrySet()) {
            ensureColumn(st, c, st.companies, e.getKey(), e.getValue());
        }
        // いまどの台にいるか（別の台にいる人の所持金を触らないため）と、サブ垢の見張り用の IP のハッシュ
        ensureColumn(st, c, st.players, "online_server", "VARCHAR(32) NULL");
        ensureColumn(st, c, st.players, "ip_hash", "CHAR(64) NULL");
        // 運営への通知（Discord）を送ったか
        ensureColumn(st, c, st.adminLog, "alerted", "TINYINT NOT NULL DEFAULT 0");
        // 0.8.0: 業種はフルカスタム（名前 + 項目ごとの段）。旧版の業種の値（RETAIL など）はひな形に読み替える
        ensureColumn(st, c, st.companies, "ind_shop", "INT NOT NULL DEFAULT 0");
        ensureColumn(st, c, st.companies, "ind_vault", "INT NOT NULL DEFAULT 0");
        ensureColumn(st, c, st.companies, "ind_buyback", "INT NOT NULL DEFAULT 0");
        ensureColumn(st, c, st.companies, "ind_lease", "INT NOT NULL DEFAULT 0");
        ensureColumn(st, c, st.companies, "ind_bank", "TINYINT NOT NULL DEFAULT 0");
        try (Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE " + st.companies + " SET industry = '小売業', ind_shop = 2 WHERE industry = 'RETAIL'");
            s.executeUpdate("UPDATE " + st.companies + " SET industry = '製造業', ind_vault = 1, ind_buyback = 1 WHERE industry = 'MANUFACTURING'");
            s.executeUpdate("UPDATE " + st.companies + " SET industry = '金融業', ind_bank = IF(type = 'CORPORATION', 1, 0) WHERE industry = 'FINANCE'");
            s.executeUpdate("UPDATE " + st.companies + " SET industry = '建設業' WHERE industry = 'CONSTRUCTION'");
            s.executeUpdate("UPDATE " + st.companies + " SET industry = '不動産業' WHERE industry = 'REAL_ESTATE'");
        }
        // 0.8.0: 倉庫のロックを画面ごとの合言葉で照合する（同じ人が2枚開いたときの複製を塞ぐ）
        ensureColumn(st, c, p + "vault_locks", "token", "CHAR(36) NULL");
        // 0.8.0: 貸付の取り立て中の印（結果が返るまで次の取り立てを作らない）
        ensureColumn(st, c, p + "loans", "collecting_amount", "DECIMAL(20,2) NULL");
        ensureColumn(st, c, p + "loans", "collecting_at", "BIGINT NULL");
        // 0.9.0: 契約と、貸し倒れ回収の二段階処理。Vault の結果は既存の印と照合する。
        ensureColumn(st, c, p + "loans", "contract_ready", "TINYINT NOT NULL DEFAULT 0");
        ensureColumn(st, c, p + "loans", "mode", "VARCHAR(16) NOT NULL DEFAULT 'AMORTIZED'");
        ensureColumn(st, c, p + "loans", "interval_days", "INT NOT NULL DEFAULT 7");
        ensureColumn(st, c, p + "loans", "periods", "INT NULL");
        ensureColumn(st, c, p + "loans", "guarantor", "CHAR(36) NULL");
        ensureColumn(st, c, p + "loans", "borrower_ok", "TINYINT NOT NULL DEFAULT 0");
        ensureColumn(st, c, p + "loans", "guarantor_ok", "TINYINT NOT NULL DEFAULT 0");
        ensureColumn(st, c, p + "loans", "collateral", "DECIMAL(20,2) NOT NULL DEFAULT 0");
        ensureColumn(st, c, p + "loans", "collateral_held", "DECIMAL(20,2) NOT NULL DEFAULT 0");
        ensureColumn(st, c, p + "loans", "debt_remaining", "DECIMAL(20,2) NOT NULL DEFAULT 0");
        ensureColumn(st, c, p + "loans", "request_id", "BIGINT NULL");
        ensureColumn(st, c, p + "loans", "recovery_stage", "INT NOT NULL DEFAULT 0");
        ensureColumn(st, c, p + "loans", "collecting_uuid", "CHAR(36) NULL");
        ensureColumn(st, c, p + "loans", "collecting_server", "VARCHAR(32) NULL");
        // 種類と時刻での集計（決算・HP の売上ランキング・小売の独占の監視）用
        ensureIndex(st, c, st.ledger, "idx_kind_at", "(kind, at)");
        ensureIndex(st, c, st.adminLog, "idx_alert", "(alerted, action)");
    }

    private static void ensureIndex(CompanyStorage st, Connection c, String table, String name, String cols) throws SQLException {
        Integer n = st.one(c, "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()"
                + " AND TABLE_NAME = ? AND INDEX_NAME = ?", rs -> rs.getInt(1), table, name);
        if (n == null || n == 0) {
            try (Statement s = c.createStatement()) {
                s.execute("ALTER TABLE " + table + " ADD INDEX " + name + " " + cols);
            }
        }
    }

    private static void ensureColumn(CompanyStorage st, Connection c, String table, String column, String def)
            throws SQLException {
        Integer n = st.one(c, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()"
                + " AND TABLE_NAME = ? AND COLUMN_NAME = ?", rs -> rs.getInt(1), table, column);
        if (n == null || n == 0) {
            try (Statement s = c.createStatement()) {
                s.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + def);
            }
        }
    }
}
