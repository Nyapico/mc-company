package net.domcraft.domcompany.storage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyStatus;
import net.domcraft.domcompany.model.CompanyType;
import net.domcraft.domcompany.model.Industry;
import net.domcraft.domcompany.model.LedgerEntry;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.model.Perm;
import net.domcraft.domcompany.model.Rank;

/**
 * 表の定義と SQL。業務の判断（権限・条件）はサービス側で行い、ここは読み書きだけを持つ。
 *
 * <p>時刻はすべてエポックミリ秒の BIGINT で持つ（3台・DB のタイムゾーンの違いに左右されない）。
 * 金額は DECIMAL(20,2)。列名に {@code rank} を使わない（MySQL 8 の予約語）。
 */
public final class CompanyStorage {

    @FunctionalInterface
    public interface Mapper<T> {
        T map(ResultSet rs) throws SQLException;
    }

    public record PlayerRow(UUID uuid, String name, long lastSeen, int companyCount, Long activeCompany) {
    }

    public record RankSetting(Rank rank, String displayName, int perms, BigDecimal dailyLimit) {
    }

    public record Invite(long companyId, UUID uuid, UUID invitedBy, long expiresAt) {
    }

    public record Notice(long id, UUID uuid, Long companyId, long at, String text) {
    }

    public record News(long id, long at, Long companyId, String kind, String text) {
    }

    public final Database db;
    public final String prefix;
    public final String companies;
    public final String members;
    public final String players;
    public final String rankSettings;
    public final String ledger;
    public final String withdrawDaily;
    public final String pending;
    public final String invites;
    public final String notices;
    public final String news;
    public final String adminLog;

    public CompanyStorage(Database db, String prefix) {
        if (!prefix.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("table-prefix に使えるのは英数字と _ だけです: " + prefix);
        }
        this.db = db;
        this.prefix = prefix;
        this.companies = prefix + "companies";
        this.members = prefix + "members";
        this.players = prefix + "players";
        this.rankSettings = prefix + "rank_settings";
        this.ledger = prefix + "ledger";
        this.withdrawDaily = prefix + "withdraw_daily";
        this.pending = prefix + "pending_actions";
        this.invites = prefix + "invites";
        this.notices = prefix + "notices";
        this.news = prefix + "news";
        this.adminLog = prefix + "admin_log";
    }

    // ------------------------------------------------------------------ 表

    public void init() throws SQLException {
        String tail = ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";
        db.read(c -> {
            try (Statement st = c.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS " + companies + " ("
                        + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                        // 解散した会社は名前とタグの後ろに #id を付けて空ける。そのぶん長めに取る
                        + "name VARCHAR(40) NOT NULL UNIQUE,"
                        + "tag VARCHAR(16) NOT NULL UNIQUE,"
                        + "type VARCHAR(16) NOT NULL,"
                        + "industry VARCHAR(16) NOT NULL,"
                        + "industry_changed_at BIGINT NULL,"
                        + "level INT NOT NULL DEFAULT 1,"
                        + "balance DECIMAL(20,2) NOT NULL DEFAULT 0,"
                        + "capital DECIMAL(20,2) NOT NULL DEFAULT 0,"
                        + "deposits_total DECIMAL(20,2) NOT NULL DEFAULT 0,"
                        + "status VARCHAR(16) NOT NULL,"
                        + "suspended_until BIGINT NULL,"
                        + "acting_uuid CHAR(36) NULL,"
                        + "next_fee_at BIGINT NOT NULL,"
                        + "unpaid_count INT NOT NULL DEFAULT 0,"
                        + "created_at BIGINT NOT NULL,"
                        + "dissolved_at BIGINT NULL,"
                        + "INDEX(status), INDEX(next_fee_at)" + tail);
                st.execute("CREATE TABLE IF NOT EXISTS " + members + " ("
                        + "company_id BIGINT NOT NULL,"
                        + "uuid CHAR(36) NOT NULL,"
                        + "role VARCHAR(16) NOT NULL,"
                        + "joined_at BIGINT NOT NULL,"
                        + "PRIMARY KEY(company_id, uuid), INDEX(uuid)" + tail);
                st.execute("CREATE TABLE IF NOT EXISTS " + players + " ("
                        + "uuid CHAR(36) PRIMARY KEY,"
                        + "name VARCHAR(16) NOT NULL,"
                        + "last_seen BIGINT NOT NULL,"
                        + "company_count INT NOT NULL DEFAULT 0,"
                        + "active_company BIGINT NULL,"
                        + "INDEX(name)" + tail);
                st.execute("CREATE TABLE IF NOT EXISTS " + rankSettings + " ("
                        + "company_id BIGINT NOT NULL,"
                        + "role VARCHAR(16) NOT NULL,"
                        + "display_name VARCHAR(32) NOT NULL,"
                        + "perms INT NOT NULL DEFAULT 0,"
                        + "daily_withdraw_limit DECIMAL(20,2) NOT NULL DEFAULT 0,"
                        + "PRIMARY KEY(company_id, role)" + tail);
                st.execute("CREATE TABLE IF NOT EXISTS " + ledger + " ("
                        + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                        + "company_id BIGINT NOT NULL,"
                        + "at BIGINT NOT NULL,"
                        + "actor_uuid CHAR(36) NULL,"
                        + "kind VARCHAR(24) NOT NULL,"
                        + "amount DECIMAL(20,2) NOT NULL,"
                        + "balance_after DECIMAL(20,2) NOT NULL,"
                        + "memo VARCHAR(100) NULL,"
                        + "INDEX(company_id, id)" + tail);
                st.execute("CREATE TABLE IF NOT EXISTS " + withdrawDaily + " ("
                        + "company_id BIGINT NOT NULL,"
                        + "uuid CHAR(36) NOT NULL,"
                        + "day CHAR(10) NOT NULL,"
                        + "amount DECIMAL(20,2) NOT NULL DEFAULT 0,"
                        + "PRIMARY KEY(company_id, uuid, day)" + tail);
                st.execute("CREATE TABLE IF NOT EXISTS " + pending + " ("
                        + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                        + "company_id BIGINT NOT NULL,"
                        + "kind VARCHAR(32) NOT NULL,"
                        + "payload VARCHAR(200) NOT NULL DEFAULT '',"
                        + "requested_by CHAR(36) NULL,"
                        + "requested_at BIGINT NOT NULL,"
                        + "execute_at BIGINT NOT NULL,"
                        + "status VARCHAR(16) NOT NULL,"
                        + "resolved_by CHAR(36) NULL,"
                        + "note VARCHAR(255) NULL,"
                        + "INDEX(status, execute_at), INDEX(company_id)" + tail);
                st.execute("CREATE TABLE IF NOT EXISTS " + invites + " ("
                        + "company_id BIGINT NOT NULL,"
                        + "uuid CHAR(36) NOT NULL,"
                        + "invited_by CHAR(36) NOT NULL,"
                        + "expires_at BIGINT NOT NULL,"
                        + "PRIMARY KEY(company_id, uuid), INDEX(uuid)" + tail);
                st.execute("CREATE TABLE IF NOT EXISTS " + notices + " ("
                        + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                        + "uuid CHAR(36) NOT NULL,"
                        + "company_id BIGINT NULL,"
                        + "at BIGINT NOT NULL,"
                        + "text VARCHAR(255) NOT NULL,"
                        + "read_at BIGINT NULL,"
                        + "INDEX(uuid, read_at)" + tail);
                st.execute("CREATE TABLE IF NOT EXISTS " + news + " ("
                        + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                        + "at BIGINT NOT NULL,"
                        + "company_id BIGINT NULL,"
                        + "kind VARCHAR(32) NOT NULL,"
                        + "text VARCHAR(255) NOT NULL" + tail);
                st.execute("CREATE TABLE IF NOT EXISTS " + adminLog + " ("
                        + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                        + "at BIGINT NOT NULL,"
                        + "admin_uuid CHAR(36) NULL,"
                        + "target_company BIGINT NULL,"
                        + "target_uuid CHAR(36) NULL,"
                        + "action VARCHAR(32) NOT NULL,"
                        + "reason VARCHAR(255) NULL" + tail);
            }
            Schema.create(this, c);
            return null;
        });
    }

    /** 自己試験の表だけを消す。本物の接頭辞では動かない。 */
    public void dropAll() throws SQLException {
        if (!prefix.contains("selftest")) {
            throw new IllegalStateException("自己試験以外の表は消せません: " + prefix);
        }
        db.read(c -> {
            try (Statement st = c.createStatement()) {
                for (String t : List.of(companies, members, players, rankSettings, ledger, withdrawDaily,
                        pending, invites, notices, news, adminLog)) {
                    st.execute("DROP TABLE IF EXISTS " + t);
                }
                for (String t : Schema.TABLES) {
                    st.execute("DROP TABLE IF EXISTS " + prefix + t);
                }
            }
            return null;
        });
    }

    // ------------------------------------------------------------------ 汎用

    public int exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        }
    }

    public long insert(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bind(ps, args);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        }
    }

    public <T> List<T> list(Connection c, String sql, Mapper<T> mapper, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<T> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(mapper.map(rs));
                }
                return out;
            }
        }
    }

    public <T> T one(Connection c, String sql, Mapper<T> mapper, Object... args) throws SQLException {
        List<T> l = list(c, sql, mapper, args);
        return l.isEmpty() ? null : l.get(0);
    }

    private static void bind(PreparedStatement ps, Object[] args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            int idx = i + 1;
            if (a == null) {
                ps.setNull(idx, Types.NULL);
            } else if (a instanceof UUID u) {
                ps.setString(idx, u.toString());
            } else if (a instanceof Enum<?> e) {
                ps.setString(idx, e.name());
            } else if (a instanceof BigDecimal b) {
                ps.setBigDecimal(idx, b.setScale(2, RoundingMode.DOWN));
            } else {
                ps.setObject(idx, a);
            }
        }
    }

    private static UUID uuid(ResultSet rs, String col) throws SQLException {
        String s = rs.getString(col);
        return s == null ? null : UUID.fromString(s);
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    // ------------------------------------------------------------------ 写像

    public Company company(ResultSet rs) throws SQLException {
        return new Company(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("tag"),
                CompanyType.valueOf(rs.getString("type")),
                new Industry(rs.getString("industry"), rs.getInt("ind_shop"), rs.getInt("ind_vault"), rs.getInt("ind_buyback"),
                        rs.getInt("ind_lease"), rs.getInt("ind_bank") != 0),
                nullableLong(rs, "industry_changed_at"),
                rs.getInt("level"),
                rs.getBigDecimal("balance"),
                rs.getBigDecimal("capital"),
                rs.getBigDecimal("deposits_total"),
                CompanyStatus.valueOf(rs.getString("status")),
                nullableLong(rs, "suspended_until"),
                uuid(rs, "acting_uuid"),
                rs.getLong("next_fee_at"),
                rs.getInt("unpaid_count"),
                rs.getLong("created_at"),
                nullableLong(rs, "dissolved_at"),
                rs.getLong("shares_issued"),
                rs.getLong("shares_authorized"),
                rs.getInt("listed") != 0,
                rs.getBigDecimal("deposit_rate"),
                rs.getInt("payroll_streak"));
    }

    private Member member(ResultSet rs) throws SQLException {
        String name = rs.getString("name");
        long seen = rs.getLong("last_seen");
        return new Member(rs.getLong("company_id"), uuid(rs, "uuid"), name == null ? "?" : name,
                Rank.valueOf(rs.getString("role")), rs.getLong("joined_at"), seen);
    }

    private PendingAction pendingAction(ResultSet rs) throws SQLException {
        return new PendingAction(rs.getLong("id"), rs.getLong("company_id"),
                PendingAction.Kind.valueOf(rs.getString("kind")), rs.getString("payload"),
                uuid(rs, "requested_by"), rs.getLong("requested_at"), rs.getLong("execute_at"),
                PendingAction.Status.valueOf(rs.getString("status")), uuid(rs, "resolved_by"),
                rs.getString("note"));
    }

    // ------------------------------------------------------------------ プレイヤー

    public void upsertPlayer(Connection c, UUID uuid, String name, long now) throws SQLException {
        exec(c, "INSERT INTO " + players + " (uuid, name, last_seen) VALUES (?, ?, ?)"
                + " ON DUPLICATE KEY UPDATE name = VALUES(name), last_seen = VALUES(last_seen)", uuid, name, now);
    }

    public void touch(Connection c, Collection<UUID> uuids, long now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE " + players + " SET last_seen = ? WHERE uuid = ?")) {
            for (UUID u : uuids) {
                ps.setLong(1, now);
                ps.setString(2, u.toString());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    public PlayerRow player(Connection c, UUID uuid, boolean lock) throws SQLException {
        return one(c, "SELECT * FROM " + players + " WHERE uuid = ?" + (lock ? " FOR UPDATE" : ""),
                rs -> new PlayerRow(uuid(rs, "uuid"), rs.getString("name"), rs.getLong("last_seen"),
                        rs.getInt("company_count"), nullableLong(rs, "active_company")), uuid);
    }

    /** 名前から引く（大文字小文字は区別しない）。同じ名前が複数あれば最後にログインした人。 */
    public PlayerRow playerByName(Connection c, String name) throws SQLException {
        return one(c, "SELECT * FROM " + players + " WHERE name = ? ORDER BY last_seen DESC LIMIT 1",
                rs -> new PlayerRow(uuid(rs, "uuid"), rs.getString("name"), rs.getLong("last_seen"),
                        rs.getInt("company_count"), nullableLong(rs, "active_company")), name);
    }

    /**
     * その人がいま別の台にいるか（online_server が自分の台以外）。
     * 別の台にいる人の所持金は、その台の Vault のキャッシュとぶつかるので外から触らない。
     */
    public boolean onlineElsewhere(Connection c, UUID uuid, String server) throws SQLException {
        String s = one(c, "SELECT online_server FROM " + players + " WHERE uuid = ?", rs -> rs.getString(1), uuid);
        return s != null && !s.equals(server);
    }

    /** 所属数を1増やす。上限に達していれば何もせず false。3台から同時に来ても上限を超えない。 */
    public boolean tryJoinCount(Connection c, UUID uuid, int max) throws SQLException {
        return exec(c, "UPDATE " + players + " SET company_count = company_count + 1"
                + " WHERE uuid = ? AND company_count < ?", uuid, max) == 1;
    }

    /** 所属数を1減らし、操作対象の会社がそこなら外す。 */
    public void leaveCount(Connection c, UUID uuid, long companyId) throws SQLException {
        exec(c, "UPDATE " + players + " SET company_count = GREATEST(company_count - 1, 0),"
                + " active_company = IF(active_company = ?, NULL, active_company) WHERE uuid = ?", companyId, uuid);
    }

    public void setActive(Connection c, UUID uuid, Long companyId) throws SQLException {
        exec(c, "UPDATE " + players + " SET active_company = ? WHERE uuid = ?", companyId, uuid);
    }

    // ------------------------------------------------------------------ 会社

    public Company company(Connection c, long id, boolean lock) throws SQLException {
        return one(c, "SELECT * FROM " + companies + " WHERE id = ?" + (lock ? " FOR UPDATE" : ""), this::company, id);
    }

    public Company companyByTag(Connection c, String tag) throws SQLException {
        return one(c, "SELECT * FROM " + companies + " WHERE tag = ? AND status <> 'DISSOLVED'", this::company, tag);
    }

    public Company companyByName(Connection c, String name) throws SQLException {
        return one(c, "SELECT * FROM " + companies + " WHERE name = ? AND status <> 'DISSOLVED'", this::company, name);
    }

    /** その人が所属している会社（入社順）。 */
    public List<Company> companiesOf(Connection c, UUID uuid) throws SQLException {
        return list(c, "SELECT co.* FROM " + companies + " co JOIN " + members + " m ON m.company_id = co.id"
                + " WHERE m.uuid = ? ORDER BY m.joined_at", this::company, uuid);
    }

    public List<Company> activeCompanies(Connection c, int offset, int limit) throws SQLException {
        return list(c, "SELECT * FROM " + companies + " WHERE status <> 'DISSOLVED'"
                + " ORDER BY level DESC, created_at LIMIT ? OFFSET ?", this::company, limit, offset);
    }

    public int countActiveCompanies(Connection c) throws SQLException {
        Integer n = one(c, "SELECT COUNT(*) FROM " + companies + " WHERE status <> 'DISSOLVED'", rs -> rs.getInt(1));
        return n == null ? 0 : n;
    }

    public List<Long> companyIdsNotDissolved(Connection c) throws SQLException {
        return list(c, "SELECT id FROM " + companies + " WHERE status <> 'DISSOLVED'", rs -> rs.getLong(1));
    }

    public List<Long> companyIdsFeeDue(Connection c, long now) throws SQLException {
        return list(c, "SELECT id FROM " + companies + " WHERE status <> 'DISSOLVED' AND next_fee_at <= ?",
                rs -> rs.getLong(1), now);
    }

    public long insertCompany(Connection c, String name, String tag, CompanyType type, Industry industry,
                              BigDecimal capital, long now, long nextFeeAt) throws SQLException {
        return insert(c, "INSERT INTO " + companies + " (name, tag, type, industry, ind_shop, ind_vault, ind_buyback, ind_lease, ind_bank,"
                        + " level, balance, capital, deposits_total, status, next_fee_at, unpaid_count, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0, ?, 0, 'ACTIVE', ?, 0, ?)",
                name, tag, type, industry.name(), industry.shop(), industry.vault(), industry.buyback(), industry.lease(),
                industry.bank() ? 1 : 0, capital, nextFeeAt, now);
    }

    /** 業種を書き換える（名前と段）。 */
    public void updateIndustry(Connection c, long companyId, Industry industry, long now) throws SQLException {
        exec(c, "UPDATE " + companies + " SET industry = ?, ind_shop = ?, ind_vault = ?, ind_buyback = ?, ind_lease = ?, ind_bank = ?,"
                        + " industry_changed_at = ? WHERE id = ?",
                industry.name(), industry.shop(), industry.vault(), industry.buyback(), industry.lease(), industry.bank() ? 1 : 0,
                now, companyId);
    }

    /**
     * 口座を増減して台帳に1行書く。呼ぶ側が会社の行を FOR UPDATE で押さえ、
     * 残高の条件を確かめてから呼ぶこと。返り値は取引後の残高。
     */
    public BigDecimal moveMoney(Connection c, Company locked, BigDecimal delta, long now, UUID actor,
                                LedgerKind kind, String memo) throws SQLException {
        BigDecimal after = locked.balance().add(delta).setScale(2, RoundingMode.DOWN);
        if (after.signum() < 0) {
            throw new IllegalStateException("残高が負になる操作です（会社 " + locked.id() + "）");
        }
        exec(c, "UPDATE " + companies + " SET balance = ? WHERE id = ?", after, locked.id());
        exec(c, "INSERT INTO " + ledger + " (company_id, at, actor_uuid, kind, amount, balance_after, memo)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)", locked.id(), now, actor, kind, delta, after, trim(memo, 100));
        return after;
    }

    public List<LedgerEntry> ledger(Connection c, long companyId, int offset, int limit) throws SQLException {
        return list(c, "SELECT l.*, p.name FROM " + ledger + " l LEFT JOIN " + players + " p ON p.uuid = l.actor_uuid"
                        + " WHERE l.company_id = ? ORDER BY l.id DESC LIMIT ? OFFSET ?",
                rs -> new LedgerEntry(rs.getLong("id"), rs.getLong("at"), uuid(rs, "actor_uuid"), rs.getString("name"),
                        LedgerKind.valueOf(rs.getString("kind")), rs.getBigDecimal("amount"),
                        rs.getBigDecimal("balance_after"), rs.getString("memo")),
                companyId, limit, offset);
    }

    public int countLedger(Connection c, long companyId) throws SQLException {
        Integer n = one(c, "SELECT COUNT(*) FROM " + ledger + " WHERE company_id = ?", rs -> rs.getInt(1), companyId);
        return n == null ? 0 : n;
    }

    // ------------------------------------------------------------------ 社員

    public List<Member> members(Connection c, long companyId) throws SQLException {
        return list(c, "SELECT m.*, p.name, p.last_seen FROM " + members + " m LEFT JOIN " + players
                + " p ON p.uuid = m.uuid WHERE m.company_id = ?"
                + " ORDER BY FIELD(m.role, 'PRESIDENT', 'VICE', 'EXECUTIVE', 'EMPLOYEE', 'TRAINEE'), m.joined_at",
                this::member, companyId);
    }

    public Member member(Connection c, long companyId, UUID uuid) throws SQLException {
        return one(c, "SELECT m.*, p.name, p.last_seen FROM " + members + " m LEFT JOIN " + players
                + " p ON p.uuid = m.uuid WHERE m.company_id = ? AND m.uuid = ?", this::member, companyId, uuid);
    }

    public void insertMember(Connection c, long companyId, UUID uuid, Rank rank, long now) throws SQLException {
        exec(c, "INSERT INTO " + members + " (company_id, uuid, role, joined_at) VALUES (?, ?, ?, ?)",
                companyId, uuid, rank, now);
    }

    public void deleteMember(Connection c, long companyId, UUID uuid) throws SQLException {
        exec(c, "DELETE FROM " + members + " WHERE company_id = ? AND uuid = ?", companyId, uuid);
    }

    public void setRank(Connection c, long companyId, UUID uuid, Rank rank) throws SQLException {
        exec(c, "UPDATE " + members + " SET role = ? WHERE company_id = ? AND uuid = ?", rank, companyId, uuid);
    }

    public int countMembers(Connection c, long companyId) throws SQLException {
        Integer n = one(c, "SELECT COUNT(*) FROM " + members + " WHERE company_id = ?", rs -> rs.getInt(1), companyId);
        return n == null ? 0 : n;
    }

    public int countRank(Connection c, long companyId, Rank rank) throws SQLException {
        Integer n = one(c, "SELECT COUNT(*) FROM " + members + " WHERE company_id = ? AND role = ?",
                rs -> rs.getInt(1), companyId, rank);
        return n == null ? 0 : n;
    }

    // ------------------------------------------------------------------ 階級設定

    public void insertDefaultRankSettings(Connection c, long companyId) throws SQLException {
        for (Rank r : Rank.values()) {
            int perms = switch (r) {
                case PRESIDENT, VICE -> 0;
                case EXECUTIVE -> Perm.bits(Perm.DEPOSIT, Perm.WITHDRAW, Perm.INVITE, Perm.KICK, Perm.PROMOTE, Perm.VIEW_LOG,
                        Perm.DELIVER, Perm.SHOP);
                case EMPLOYEE -> Perm.bits(Perm.DEPOSIT, Perm.VIEW_LOG, Perm.DELIVER);
                case TRAINEE -> Perm.bits(Perm.DEPOSIT, Perm.DELIVER);
            };
            BigDecimal limit = r == Rank.EXECUTIVE ? new BigDecimal("50000") : BigDecimal.ZERO;
            exec(c, "INSERT IGNORE INTO " + rankSettings + " (company_id, role, display_name, perms, daily_withdraw_limit)"
                    + " VALUES (?, ?, ?, ?, ?)", companyId, r, r.label(), perms, limit);
        }
    }

    public Map<Rank, RankSetting> rankSettings(Connection c, long companyId) throws SQLException {
        Map<Rank, RankSetting> out = new EnumMap<>(Rank.class);
        for (RankSetting s : list(c, "SELECT * FROM " + rankSettings + " WHERE company_id = ?",
                rs -> new RankSetting(Rank.valueOf(rs.getString("role")), rs.getString("display_name"),
                        rs.getInt("perms"), rs.getBigDecimal("daily_withdraw_limit")), companyId)) {
            out.put(s.rank(), s);
        }
        for (Rank r : Rank.values()) {
            out.putIfAbsent(r, new RankSetting(r, r.label(), 0, BigDecimal.ZERO));
        }
        return out;
    }

    // ------------------------------------------------------------------ 1日の出金上限

    /**
     * 今日の出金累計に amount を足す。足すと上限を超えるなら何もせず false。
     * 行を FOR UPDATE で押さえるので、同じ人が2台から同時に引き出しても上限を超えない。
     */
    public boolean useDailyLimit(Connection c, long companyId, UUID uuid, String day, BigDecimal amount,
                                 BigDecimal limit) throws SQLException {
        exec(c, "INSERT IGNORE INTO " + withdrawDaily + " (company_id, uuid, day, amount) VALUES (?, ?, ?, 0)",
                companyId, uuid, day);
        BigDecimal used = one(c, "SELECT amount FROM " + withdrawDaily + " WHERE company_id = ? AND uuid = ? AND day = ?"
                + " FOR UPDATE", rs -> rs.getBigDecimal(1), companyId, uuid, day);
        if (used == null || used.add(amount).compareTo(limit) > 0) {
            return false;
        }
        exec(c, "UPDATE " + withdrawDaily + " SET amount = amount + ? WHERE company_id = ? AND uuid = ? AND day = ?",
                amount, companyId, uuid, day);
        return true;
    }

    public void refundDailyLimit(Connection c, long companyId, UUID uuid, String day, BigDecimal amount) throws SQLException {
        exec(c, "UPDATE " + withdrawDaily + " SET amount = GREATEST(amount - ?, 0)"
                + " WHERE company_id = ? AND uuid = ? AND day = ?", amount, companyId, uuid, day);
    }

    public BigDecimal dailyUsed(Connection c, long companyId, UUID uuid, String day) throws SQLException {
        BigDecimal used = one(c, "SELECT amount FROM " + withdrawDaily + " WHERE company_id = ? AND uuid = ? AND day = ?",
                rs -> rs.getBigDecimal(1), companyId, uuid, day);
        return used == null ? BigDecimal.ZERO : used;
    }

    // ------------------------------------------------------------------ 招待

    public void upsertInvite(Connection c, long companyId, UUID uuid, UUID by, long expiresAt) throws SQLException {
        exec(c, "INSERT INTO " + invites + " (company_id, uuid, invited_by, expires_at) VALUES (?, ?, ?, ?)"
                + " ON DUPLICATE KEY UPDATE invited_by = VALUES(invited_by), expires_at = VALUES(expires_at)",
                companyId, uuid, by, expiresAt);
    }

    public Invite invite(Connection c, long companyId, UUID uuid) throws SQLException {
        return one(c, "SELECT * FROM " + invites + " WHERE company_id = ? AND uuid = ?",
                rs -> new Invite(rs.getLong("company_id"), uuid(rs, "uuid"), uuid(rs, "invited_by"), rs.getLong("expires_at")),
                companyId, uuid);
    }

    public List<Company> invitedCompanies(Connection c, UUID uuid, long now) throws SQLException {
        return list(c, "SELECT co.* FROM " + invites + " i JOIN " + companies + " co ON co.id = i.company_id"
                + " WHERE i.uuid = ? AND i.expires_at > ? AND co.status <> 'DISSOLVED'", this::company, uuid, now);
    }

    public void deleteInvite(Connection c, long companyId, UUID uuid) throws SQLException {
        exec(c, "DELETE FROM " + invites + " WHERE company_id = ? AND uuid = ?", companyId, uuid);
    }

    public int deleteExpiredInvites(Connection c, long now) throws SQLException {
        return exec(c, "DELETE FROM " + invites + " WHERE expires_at <= ?", now);
    }

    // ------------------------------------------------------------------ 重大操作

    public long insertPending(Connection c, long companyId, PendingAction.Kind kind, String payload, UUID by,
                              long now, long executeAt) throws SQLException {
        return insert(c, "INSERT INTO " + pending + " (company_id, kind, payload, requested_by, requested_at, execute_at, status)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'PENDING')", companyId, kind, payload, by, now, executeAt);
    }

    public PendingAction pending(Connection c, long id, boolean lock) throws SQLException {
        return one(c, "SELECT * FROM " + pending + " WHERE id = ?" + (lock ? " FOR UPDATE" : ""), this::pendingAction, id);
    }

    public List<PendingAction> pendingOf(Connection c, long companyId) throws SQLException {
        return list(c, "SELECT * FROM " + pending + " WHERE company_id = ? AND status = 'PENDING' ORDER BY execute_at",
                this::pendingAction, companyId);
    }

    public List<Long> duePendingIds(Connection c, long now) throws SQLException {
        return list(c, "SELECT id FROM " + pending + " WHERE status = 'PENDING' AND execute_at <= ? ORDER BY execute_at",
                rs -> rs.getLong(1), now);
    }

    public void resolvePending(Connection c, long id, PendingAction.Status status, UUID by, String note) throws SQLException {
        exec(c, "UPDATE " + pending + " SET status = ?, resolved_by = ?, note = ? WHERE id = ?",
                status, by, trim(note, 255), id);
    }

    public void cancelAllPending(Connection c, long companyId, String note) throws SQLException {
        exec(c, "UPDATE " + pending + " SET status = 'CANCELLED', note = ? WHERE company_id = ? AND status = 'PENDING'",
                trim(note, 255), companyId);
    }

    // ------------------------------------------------------------------ 通知・官報・管理記録

    public void notice(Connection c, UUID uuid, Long companyId, String text, long now) throws SQLException {
        exec(c, "INSERT INTO " + notices + " (uuid, company_id, at, text) VALUES (?, ?, ?, ?)",
                uuid, companyId, now, trim(text, 255));
    }

    /** 会社の全員に通知する。 */
    public void noticeAll(Connection c, long companyId, String text, long now) throws SQLException {
        exec(c, "INSERT INTO " + notices + " (uuid, company_id, at, text) SELECT uuid, ?, ?, ? FROM " + members
                + " WHERE company_id = ?", companyId, now, trim(text, 255), companyId);
    }

    /** 社長・副社長に通知する。 */
    public void noticeOfficers(Connection c, long companyId, String text, long now) throws SQLException {
        exec(c, "INSERT INTO " + notices + " (uuid, company_id, at, text) SELECT uuid, ?, ?, ? FROM " + members
                + " WHERE company_id = ? AND role IN ('PRESIDENT', 'VICE')", companyId, now, trim(text, 255), companyId);
    }

    public List<Notice> unreadNotices(Connection c, Collection<UUID> uuids) throws SQLException {
        if (uuids.isEmpty()) {
            return List.of();
        }
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < uuids.size(); i++) {
            in.append(i == 0 ? "?" : ", ?");
        }
        return list(c, "SELECT * FROM " + notices + " WHERE read_at IS NULL AND uuid IN (" + in + ") ORDER BY id LIMIT 200",
                rs -> new Notice(rs.getLong("id"), uuid(rs, "uuid"), nullableLong(rs, "company_id"), rs.getLong("at"),
                        rs.getString("text")), uuids.toArray());
    }

    /** 既読にする。この台が既読にできたときだけ true（同じ通知を2台で出さない）。 */
    public boolean markRead(Connection c, long noticeId, long now) throws SQLException {
        return exec(c, "UPDATE " + notices + " SET read_at = ? WHERE id = ? AND read_at IS NULL", now, noticeId) == 1;
    }

    public void news(Connection c, Long companyId, String kind, String text, long now) throws SQLException {
        exec(c, "INSERT INTO " + news + " (at, company_id, kind, text) VALUES (?, ?, ?, ?)",
                now, companyId, kind, trim(text, 255));
    }

    public List<News> newsPage(Connection c, int offset, int limit) throws SQLException {
        return list(c, "SELECT * FROM " + news + " ORDER BY id DESC LIMIT ? OFFSET ?",
                rs -> new News(rs.getLong("id"), rs.getLong("at"), nullableLong(rs, "company_id"),
                        rs.getString("kind"), rs.getString("text")), limit, offset);
    }

    public void adminLog(Connection c, UUID admin, Long companyId, UUID target, String action, String reason, long now)
            throws SQLException {
        exec(c, "INSERT INTO " + adminLog + " (at, admin_uuid, target_company, target_uuid, action, reason)"
                + " VALUES (?, ?, ?, ?, ?, ?)", now, admin, companyId, target, action, trim(reason, 255));
    }

    public static String trim(String s, int max) {
        if (s == null) {
            return null;
        }
        int n = s.codePointCount(0, s.length());
        return n > max ? s.substring(0, s.offsetByCodePoints(0, max)) : s;
    }
}
