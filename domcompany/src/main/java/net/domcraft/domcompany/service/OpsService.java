package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.command.Views;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 運用のための仕組み。
 *
 * <ul>
 *   <li>支払いの受け取り待ち: 人へのお金は、本人がいる台で Vault に入れる。別の台・オフラインなら DB に置き、
 *       本人がいる台（ログインした台）が受け取らせる。別の台にいる人の所持金を外から触らないため</li>
 *   <li>いまどの台にいるか: 引き落とし（家賃・返済）は、本人がいる台かオフラインのときだけ行う</li>
 *   <li>サブ垢の見張り: IP は鍵つきハッシュ（HMAC）だけを持つ。一致するかだけが分かる</li>
 *   <li>古い記録の掃除と、運営への通知（1件を1台だけが送る）</li>
 * </ul>
 */
public final class OpsService {

    /** 受け取り待ちから取り出した支払い。 */
    public record Pending(long id, UUID uuid, BigDecimal amount, String memo, long companyId, boolean refund) {
    }

    /** 送る通知。 */
    public record Alert(long id, long at, String action, String company, String target, String reason) {
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final String payouts;
    private volatile byte[] salt;

    public OpsService(Settings settings, CompanyStorage st) {
        this.settings = settings;
        this.st = st;
        this.payouts = st.prefix + "payouts";
    }

    // ------------------------------------------------------------------ 受け取り待ち

    public void enqueue(List<Payout> list, long now) throws SQLException {
        st.db.tx(c -> {
            for (Payout p : list) {
                st.exec(c, "INSERT INTO " + payouts + " (uuid, amount, memo, company_id, refund, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                        p.to(), p.amount(), CompanyStorage.trim(p.memo(), 160), p.companyId(), p.refundToCompany() ? 1 : 0, now);
            }
            return null;
        });
    }

    /** この台にいる人の受け取り待ちを取り出す（取り出した台だけが渡す）。 */
    public List<Pending> claim(Collection<UUID> online, long now) throws SQLException {
        if (online.isEmpty()) {
            return List.of();
        }
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < online.size(); i++) {
            in.append(i == 0 ? "?" : ", ?");
        }
        List<Pending> rows = st.db.read(c -> st.list(c, "SELECT * FROM " + payouts + " WHERE delivered_at IS NULL AND uuid IN (" + in + ")"
                        + " ORDER BY id LIMIT 100",
                rs -> new Pending(rs.getLong("id"), UUID.fromString(rs.getString("uuid")), rs.getBigDecimal("amount"), rs.getString("memo"),
                        rs.getLong("company_id"), rs.getInt("refund") != 0), online.toArray()));
        List<Pending> mine = new ArrayList<>();
        for (Pending p : rows) {
            boolean won = st.db.tx(c -> st.exec(c, "UPDATE " + payouts + " SET delivered_at = ? WHERE id = ? AND delivered_at IS NULL", now, p.id()) == 1);
            if (won) {
                mine.add(p);
            }
        }
        return mine;
    }

    /** Vault に入れられなかったので、受け取り待ちに戻す。 */
    public void unclaim(long id) throws SQLException {
        st.db.tx(c -> st.exec(c, "UPDATE " + payouts + " SET delivered_at = NULL WHERE id = ?", id));
    }

    // ------------------------------------------------------------------ いまどの台にいるか・IP

    public void joined(UUID uuid, String ip, long now) throws SQLException {
        String hash = ip == null ? null : hash(ip);
        st.db.tx(c -> st.exec(c, "UPDATE " + st.players + " SET online_server = ?" + (hash == null ? "" : ", ip_hash = ?") + " WHERE uuid = ?",
                hash == null ? new Object[] {settings.serverName, uuid} : new Object[] {settings.serverName, hash, uuid}));
    }

    public void quit(UUID uuid) throws SQLException {
        st.db.tx(c -> st.exec(c, "UPDATE " + st.players + " SET online_server = NULL WHERE uuid = ? AND online_server = ?", uuid, settings.serverName));
    }

    /** 起動時: この台にいたことになっている人を外す（落ちたときに残った印）。 */
    public void resetServer() throws SQLException {
        st.db.tx(c -> st.exec(c, "UPDATE " + st.players + " SET online_server = NULL WHERE online_server = ?", settings.serverName));
    }

    /** その人がいま別の台にいるか。 */
    public boolean onlineElsewhere(java.sql.Connection c, UUID uuid) throws SQLException {
        String s = st.one(c, "SELECT online_server FROM " + st.players + " WHERE uuid = ?", rs -> rs.getString(1), uuid);
        return s != null && !s.equals(settings.serverName);
    }

    public boolean onlineElsewhere(UUID uuid) throws SQLException {
        return st.db.read(c -> onlineElsewhere(c, uuid));
    }

    private String hash(String ip) throws SQLException {
        if (salt == null) {
            String v = st.db.tx(c -> {
                byte[] fresh = new byte[32];
                new SecureRandom().nextBytes(fresh);
                st.exec(c, "INSERT IGNORE INTO " + st.prefix + "meta (k, v) VALUES ('ip_salt', ?)", HexFormat.of().formatHex(fresh));
                return st.one(c, "SELECT v FROM " + st.prefix + "meta WHERE k = 'ip_salt'", rs -> rs.getString(1));
            });
            salt = HexFormat.of().parseHex(v);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(ip.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ サブ垢の見張り

    /** 会社の社員のうち、同じ IP の人の組。社外の同じ IP の人も添える。 */
    public List<String> alts(String tag) throws SQLException {
        return st.db.read(c -> {
            Company co = st.companyByTag(c, tag.toUpperCase(java.util.Locale.ROOT));
            if (co == null) {
                throw new CompanyException("タグ " + tag + " の会社はありません。");
            }
            Map<String, List<String>> groups = new LinkedHashMap<>();
            for (Member m : st.members(c, co.id())) {
                String h = st.one(c, "SELECT ip_hash FROM " + st.players + " WHERE uuid = ?", rs -> rs.getString(1), m.uuid());
                if (h != null) {
                    groups.computeIfAbsent(h, k -> new ArrayList<>()).add(m.name() + "(" + m.rank().label() + ")");
                }
            }
            List<String> out = new ArrayList<>();
            out.add(co.display() + " の同じ IP の社員（名義貸しの疑い）");
            int n = 0;
            for (Map.Entry<String, List<String>> e : groups.entrySet()) {
                List<String> others = st.list(c, "SELECT p.name FROM " + st.players + " p WHERE p.ip_hash = ? AND p.uuid NOT IN"
                        + " (SELECT uuid FROM " + st.members + " WHERE company_id = ?) LIMIT 5", rs -> rs.getString(1), e.getKey(), co.id());
                if (e.getValue().size() > 1 || !others.isEmpty()) {
                    n++;
                    out.add("§e組 " + n + ": §f" + String.join(", ", e.getValue()) + (others.isEmpty() ? "" : " §7社外: " + String.join(", ", others)));
                }
            }
            if (n == 0) {
                out.add("§7見つかりません。");
            }
            return out;
        });
    }

    /** 同じ IP どうしの約定・相対取引（馴れ合い売買の疑い）。 */
    public List<String> washTrades(String tag, int days, long now) throws SQLException {
        return st.db.read(c -> {
            Company co = st.companyByTag(c, tag.toUpperCase(java.util.Locale.ROOT));
            if (co == null) {
                throw new CompanyException("タグ " + tag + " の会社はありません。");
            }
            String p = st.players;
            List<String> out = new ArrayList<>();
            out.add(co.display() + " の同じ IP どうしの売買（直近 " + days + " 日）");
            out.addAll(st.list(c, "SELECT t.at, t.price, t.qty, pb.name AS b, ps.name AS s FROM " + st.prefix + "trades t"
                            + " JOIN " + p + " pb ON t.buyer = CONCAT('P:', pb.uuid) JOIN " + p + " ps ON t.seller = CONCAT('P:', ps.uuid)"
                            + " WHERE t.company_id = ? AND t.at >= ? AND pb.ip_hash IS NOT NULL AND pb.ip_hash = ps.ip_hash ORDER BY t.id DESC LIMIT 20",
                    rs -> "§c取引所 §7" + Views.time(rs.getLong("at"), settings.zone) + " §f" + rs.getString("s") + " → " + rs.getString("b")
                            + " " + rs.getLong("qty") + " 株 @" + Money.format(rs.getBigDecimal("price")),
                    co.id(), now - days * Settings.DAY));
            out.addAll(st.list(c, "SELECT o.created_at, o.amount, o.price, pb.name AS b, ps.name AS s FROM " + st.prefix + "share_offers o"
                            + " JOIN " + p + " pb ON o.buyer = CONCAT('P:', pb.uuid) JOIN " + p + " ps ON o.seller = CONCAT('P:', ps.uuid)"
                            + " WHERE o.company_id = ? AND o.status = 'DONE' AND o.created_at >= ? AND pb.ip_hash = ps.ip_hash LIMIT 20",
                    rs -> "§c相対取引 §7" + Views.time(rs.getLong("created_at"), settings.zone) + " §f" + rs.getString("s") + " → " + rs.getString("b")
                            + " " + rs.getLong("amount") + " 株 " + Money.format(rs.getBigDecimal("price")),
                    co.id(), now - days * Settings.DAY));
            if (out.size() == 1) {
                out.add("§7見つかりません。");
            }
            return out;
        });
    }

    /** 上場の申請に添える: 同じ IP の社員の組の数。 */
    public int altGroups(java.sql.Connection c, long companyId) throws SQLException {
        Integer n = st.one(c, "SELECT COUNT(*) FROM (SELECT p.ip_hash FROM " + st.members + " m JOIN " + st.players
                + " p ON p.uuid = m.uuid WHERE m.company_id = ? AND p.ip_hash IS NOT NULL GROUP BY p.ip_hash HAVING COUNT(*) > 1) g",
                rs -> rs.getInt(1), companyId);
        return n == null ? 0 : n;
    }

    // ------------------------------------------------------------------ 掃除

    /** 古い記録を消す（1回あたり各表 2,000 行まで。台帳・官報・運営の記録・決算・株価は消さない）。 */
    public List<Payout> cleanup(long now) throws SQLException {
        String p = st.prefix;
        String oldDay = LocalDate.ofInstant(Instant.ofEpochMilli(now - settings.keepActivity), settings.zone).toString();
        st.db.tx(c -> {
            st.exec(c, "DELETE FROM " + st.notices + " WHERE read_at IS NOT NULL AND read_at < ? LIMIT 2000", now - settings.keepReadNotices);
            st.exec(c, "DELETE FROM " + st.notices + " WHERE read_at IS NULL AND at < ? LIMIT 2000", now - settings.keepUnreadNotices);
            st.exec(c, "DELETE FROM " + p + "vault_log WHERE at < ? LIMIT 2000", now - settings.keepVaultLog);
            st.exec(c, "DELETE FROM " + p + "payslips WHERE at < ? LIMIT 2000", now - settings.keepPayslips);
            st.exec(c, "DELETE FROM " + p + "trades WHERE at < ? LIMIT 2000", now - settings.keepTrades);
            st.exec(c, "DELETE FROM " + p + "activity WHERE day < ? LIMIT 2000", oldDay);
            st.exec(c, "DELETE FROM " + p + "share_offers WHERE status NOT IN ('OFFERED', 'ACCEPTED') AND created_at < ? LIMIT 2000", now - settings.keepClosed);
            st.exec(c, "DELETE FROM " + p + "orders WHERE status <> 'OPEN' AND created_at < ? LIMIT 2000", now - settings.keepClosed);
            st.exec(c, "DELETE FROM " + payouts + " WHERE delivered_at IS NOT NULL AND delivered_at < ? LIMIT 2000", now - settings.keepClosed);
            st.exec(c, "DELETE FROM " + p + "withdraw_daily WHERE day < ? LIMIT 2000", oldDay);
            return null;
        });
        return List.of();
    }

    // ------------------------------------------------------------------ 運営への通知

    /** まだ送っていない通知を取り出す（取り出した台だけが送る）。 */
    public List<Alert> claimAlerts() throws SQLException {
        if (settings.alertActions.isEmpty()) {
            return List.of();
        }
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < settings.alertActions.size(); i++) {
            in.append(i == 0 ? "?" : ", ?");
        }
        List<Alert> rows = st.db.read(c -> st.list(c, "SELECT a.*, co.tag, co.name, p.name AS pname FROM " + st.adminLog + " a"
                        + " LEFT JOIN " + st.companies + " co ON co.id = a.target_company LEFT JOIN " + st.players + " p ON p.uuid = a.target_uuid"
                        + " WHERE a.alerted = 0 AND a.action IN (" + in + ") ORDER BY a.id LIMIT 20",
                rs -> new Alert(rs.getLong("id"), rs.getLong("at"), rs.getString("action"),
                        rs.getString("tag") == null ? null : "[" + rs.getString("tag") + "] " + rs.getString("name"),
                        rs.getString("pname"), rs.getString("reason")), settings.alertActions.toArray()));
        List<Alert> mine = new ArrayList<>();
        for (Alert a : rows) {
            if (st.db.tx(c -> st.exec(c, "UPDATE " + st.adminLog + " SET alerted = 1 WHERE id = ? AND alerted = 0", a.id()) == 1)) {
                mine.add(a);
            }
        }
        return mine;
    }

    public static String label(String action) {
        return switch (action) {
            case "MERGER_NOTICE" -> "企業結合の届出";
            case "RETAIL_DOMINANCE" -> "小売の独占の兆し";
            case "BANK_SHORT" -> "銀行の払い戻し不能（取り付け）";
            case "DEPOSIT_LOSS" -> "清算で預金を返しきれない";
            case "INTEREST_UNPAID" -> "預金の利息の未払い";
            case "LOAN_DEFAULT" -> "貸し倒れ";
            case "LISTING_APPLY" -> "上場の申請";
            case "PAYOUT_FAILED" -> "支払いの失敗（手で直す）";
            case "VAULT_SAVE_FAILED" -> "倉庫の保存の失敗";
            case "LAND_PAYOUT_FAILED" -> "町への地代の入金の失敗（手で直す）";
            case "COLLECTION_UNKNOWN" -> "貸付の取り立ての結果が不明";
            case "PAYROLL_UNPAID" -> "給与の未払いの連続";
            case "WARN" -> "処分: 警告";
            case "SUSPEND" -> "処分: 業務停止";
            case "RENAME" -> "処分: 改名命令";
            case "DISSOLVE" -> "処分: 解散命令";
            case "FINE" -> "処分: 課徴金";
            case "BAN_OFFICER" -> "処分: 役員の欠格";
            case "BLOCK" -> "処分: 差し止め";
            case "DELIST" -> "処分: 上場廃止";
            case "FORCE_SELL" -> "処分: 売却命令";
            default -> action;
        };
    }
}
