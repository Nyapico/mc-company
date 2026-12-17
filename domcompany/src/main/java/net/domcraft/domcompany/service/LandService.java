package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.command.Views;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.service.CompanyService.Ctx;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 会社の土地（DB 側）。Main の Towny の町が、町の持っている区画を会社に週の地代で貸す。
 *
 * <ul>
 *   <li>町長が区画を出す（OFFERED）→ 会社の社長・副社長が借りる（ACTIVE、1週分を前払い）</li>
 *   <li>地代は会社口座から引き、fee-rate を消して残りを町へ。町への入金は Towny のある台（Main）が
 *       town_payouts を拾って行う（どの台の定期処理でも地代は引ける）</li>
 *   <li>町からの解約は予告つき（NOTICE。最後の週は日割り）。会社からはいつでも（ENDING。前払いの分まで使える）</li>
 *   <li>続けて払えない・町が消えた → GRACE（引き上げ期間。地代なし）→ ENDED</li>
 * </ul>
 *
 * <p>区画の守り（建てる・壊す・開ける、町長の操作の取り消し）は Towny 側の {@code TownyLand} が
 * {@link Snapshot} を見て行う。DB は引かない。
 */
public final class LandService {

    public static final long WEEK = 7 * Settings.DAY;

    /** 契約の状態。LIVE は区画を守る状態。 */
    public static final List<String> LIVE = List.of("ACTIVE", "NOTICE", "ENDING", "GRACE");

    /** 区画を守るための写し（1件）。 */
    public record View(long id, long companyId, String tag, String status, long endsAt) {
    }

    /** 区画を守るための写し（全体）。キーは "world:x:z"（Towny の区画座標）。 */
    public record Snapshot(Map<String, View> byKey, Map<Long, Set<UUID>> members, Set<String> liveTowns) {
        public static final Snapshot EMPTY = new Snapshot(Map.of(), Map.of(), Set.of());

        public View at(String world, int x, int z) {
            return byKey.get(key(world, x, z));
        }

        public boolean member(long companyId, UUID uuid) {
            Set<UUID> s = members.get(companyId);
            return s != null && s.contains(uuid);
        }
    }

    /** 町への入金（Main が拾う）。 */
    public record TownPayout(long id, long leaseId, String townUuid, String world, int x, int z, BigDecimal amount, String memo) {
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final String leases;
    private final String blocks;
    private final String payouts;

    public LandService(Settings settings, CompanyStorage st, CompanyService companies, GovernanceService gov) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.leases = st.prefix + "leases";
        this.blocks = st.prefix + "lease_blocks";
        this.payouts = st.prefix + "town_payouts";
        gov.addLiquidationHook(this::onLiquidate);
    }

    public static String key(String world, int x, int z) {
        return world + ":" + x + ":" + z;
    }

    // ------------------------------------------------------------------ 町の側（呼ぶ側が Towny で町長か確かめてある）

    /** 区画を出す。町長が確かめた町の区画で、町が持っている（住民の私有でない）こと。 */
    public long offer(UUID mayor, String townUuid, String townName, String world, int x, int z, BigDecimal weeklyRent, long now)
            throws SQLException {
        BigDecimal rent = weeklyRent.setScale(2, RoundingMode.DOWN);
        if (rent.compareTo(settings.landMinRent) < 0) {
            throw new CompanyException("週の地代は " + Money.format(settings.landMinRent) + " 以上にしてください。");
        }
        return st.db.tx(c -> {
            long id = st.insert(c, "INSERT INTO " + leases + " (town_uuid, town_name, world, x, z, offered_by, weekly_rent, status, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, 'OFFERED', ?)", townUuid, CompanyStorage.trim(townName, 64), world, x, z, mayor, rent, now);
            try {
                st.exec(c, "INSERT INTO " + blocks + " (world, x, z, lease_id) VALUES (?, ?, ?, ?)", world, x, z, id);
            } catch (SQLIntegrityConstraintViolationException e) {
                throw new CompanyException("この区画はもう貸し出し中か、出してあります。");
            }
            return id;
        });
    }

    /** 出した区画を下げる（まだ借り手がいないもの）。 */
    public String withdraw(String townUuid, long id) throws SQLException {
        return st.db.tx(c -> {
            Object[] l = row(c, id);
            if (l == null || !townUuid.equals(l[1]) || !"OFFERED".equals(l[8])) {
                throw new CompanyException("下げられる区画ではありません（#" + id + "）。借り手がいるなら /company land notice で予告してください。");
            }
            end(c, id, "WITHDRAWN");
            return "#" + id + " を下げました。";
        });
    }

    /** 町からの解約。予告の日数のあとに終わる。 */
    public String noticeByTown(String townUuid, long id, long now) throws SQLException {
        return st.db.tx(c -> {
            Object[] l = row(c, id);
            if (l == null || !townUuid.equals(l[1]) || !"ACTIVE".equals(l[8])) {
                throw new CompanyException("予告できる契約ではありません（#" + id + "）。");
            }
            long ends = now + settings.landNoticeMillis;
            st.exec(c, "UPDATE " + leases + " SET status = 'NOTICE', notice_at = ?, ends_at = ? WHERE id = ?", now, ends, id);
            long companyId = (Long) l[5];
            String text = "町 " + l[2] + " から土地 #" + id + "（" + place(l) + "）の解約の予告がありました。"
                    + Views.time(ends, settings.zone) + " に終わります（最後の週の地代は日割り）。";
            st.noticeOfficers(c, companyId, text, now);
            return "#" + id + " に解約の予告をしました。" + Views.time(ends, settings.zone) + " に終わります。";
        });
    }

    /** この町が貸している区画。 */
    public List<String> townLines(String townUuid) throws SQLException {
        return st.db.read(c -> {
            List<String> out = new ArrayList<>();
            out.add("町が出している・貸している区画");
            for (Object[] r : st.list(c, "SELECT l.id, l.world, l.x, l.z, l.weekly_rent, l.status, l.ends_at, co.tag FROM " + leases + " l"
                            + " LEFT JOIN " + st.companies + " co ON co.id = l.company_id WHERE l.town_uuid = ? AND l.status IN"
                            + " ('OFFERED', 'ACTIVE', 'NOTICE', 'ENDING', 'GRACE') ORDER BY l.id",
                    rs -> new Object[] {rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getBigDecimal(5),
                            rs.getString(6), (Long) rs.getObject(7), rs.getString(8)}, townUuid)) {
                out.add("§e#" + r[0] + " §f" + r[1] + " (" + r[2] + ", " + r[3] + ") 週 " + Money.format((BigDecimal) r[4]) + " "
                        + status((String) r[5]) + (r[7] == null ? "" : " §f[" + r[7] + "]")
                        + (r[6] == null ? "" : " §7" + Views.time((Long) r[6], settings.zone) + " まで"));
            }
            if (out.size() == 1) {
                out.add("§7ありません。区画の上で /company land offer <週の地代>");
            }
            return out;
        });
    }

    // ------------------------------------------------------------------ 会社の側

    /** 借りる。社長・副社長。1週分を前払いする。 */
    public String rent(UUID actor, String tag, long id, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            companies.requireOfficer(x);
            companies.requireActive(x.co(), now);
            Object[] l = row(c, id);
            if (l == null || !"OFFERED".equals(l[8])) {
                throw new CompanyException("借りられる区画ではありません（#" + id + "）。/company land list");
            }
            Company co = x.co();
            Integer have = st.one(c, "SELECT COUNT(*) FROM " + leases + " WHERE company_id = ? AND status IN ('ACTIVE', 'NOTICE', 'ENDING')",
                    rs -> rs.getInt(1), co.id());
            int max = settings.maxLeases(co.level(), co.industry());
            if (have != null && have >= max) {
                throw new CompanyException("借りられる区画は " + max + " までです（会社レベルと業種の「区画」の段で増えます）。");
            }
            BigDecimal rent = (BigDecimal) l[7];
            if (!charge(c, co.id(), id, l, rent, "地代 #" + id + "（1週目）", now)) {
                throw new CompanyException("会社口座の自由に使える額が足りません（1週目の地代 " + Money.format(rent) + "）。");
            }
            st.exec(c, "UPDATE " + leases + " SET status = 'ACTIVE', company_id = ?, started_at = ?, paid_until = ?, missed = 0,"
                    + " next_try_at = NULL WHERE id = ?", co.id(), now, now + WEEK, id);
            st.noticeAll(c, co.id(), co.display() + " が町 " + l[2] + " の土地 #" + id + "（" + place(l) + "）を借りました。", now);
            st.notice(c, UUID.fromString((String) l[6]), null, "町 " + l[2] + " の土地 #" + id + " を " + co.display()
                    + " が借りました（週 " + Money.format(rent) + "）。", now);
            return co.display() + " が土地 #" + id + "（" + place(l) + "）を借りました。週 " + Money.format(rent) + "（次は "
                    + Views.time(now + WEEK, settings.zone) + "）。";
        });
    }

    /** 会社から解約する。前払いした分の終わりまで使える（返金はない）。 */
    public String cancelByCompany(UUID actor, String tag, long id, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            companies.requireOfficer(x);
            Object[] l = row(c, id);
            if (l == null || l[5] == null || (Long) l[5] != x.co().id() || !("ACTIVE".equals(l[8]) || "NOTICE".equals(l[8]))) {
                throw new CompanyException("解約できる契約ではありません（#" + id + "）。");
            }
            long paidUntil = (Long) l[9];
            long ends = "NOTICE".equals(l[8]) ? Math.min(paidUntil, (Long) l[10]) : paidUntil;
            ends = Math.max(ends, now);
            st.exec(c, "UPDATE " + leases + " SET status = 'ENDING', ends_at = ? WHERE id = ?", ends, id);
            st.notice(c, UUID.fromString((String) l[6]), null, x.co().display() + " が土地 #" + id + " を解約しました（"
                    + Views.time(ends, settings.zone) + " まで使えます）。", now);
            return "土地 #" + id + " を解約しました。" + Views.time(ends, settings.zone) + " まで使えます（前払いの返金はありません）。";
        });
    }

    /** 借りられる区画の一覧。 */
    public List<String> market(int page) throws SQLException {
        return st.db.read(c -> {
            List<String> out = new ArrayList<>();
            out.add("借りられる土地（" + page + " ページ目）");
            for (Object[] r : st.list(c, "SELECT id, town_name, world, x, z, weekly_rent FROM " + leases + " WHERE status = 'OFFERED'"
                            + " ORDER BY id LIMIT 10 OFFSET ?",
                    rs -> new Object[] {rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5), rs.getBigDecimal(6)},
                    (page - 1) * 10)) {
                out.add("§e#" + r[0] + " §f町 " + r[1] + " §7" + r[2] + " 区画(" + r[3] + ", " + r[4] + ") ブロック("
                        + ((Integer) r[3] * 16) + ", " + ((Integer) r[4] * 16) + ") §f週 " + Money.format((BigDecimal) r[5])
                        + " §8→ /company land rent " + r[0]);
            }
            if (out.size() == 1) {
                out.add("§7ありません。");
            }
            return out;
        });
    }

    /** 会社が借りている区画。 */
    public List<String> mine(UUID actor, String tag) throws SQLException {
        return st.db.read(c -> {
            Ctx x = companies.ctx(c, actor, tag, false);
            Company co = x.co();
            List<String> out = new ArrayList<>();
            int have = 0;
            List<String> rows = new ArrayList<>();
            for (Object[] r : st.list(c, "SELECT id, town_name, world, x, z, weekly_rent, status, paid_until, ends_at FROM " + leases
                            + " WHERE company_id = ? AND status IN ('ACTIVE', 'NOTICE', 'ENDING', 'GRACE') ORDER BY id",
                    rs -> new Object[] {rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5), rs.getBigDecimal(6),
                            rs.getString(7), (Long) rs.getObject(8), (Long) rs.getObject(9)}, co.id())) {
                if (!"GRACE".equals(r[6])) {
                    have++;
                }
                rows.add("§e#" + r[0] + " §f町 " + r[1] + " §7" + r[2] + " ブロック(" + ((Integer) r[3] * 16) + ", " + ((Integer) r[4] * 16)
                        + ") §f週 " + Money.format((BigDecimal) r[5]) + " " + status((String) r[6])
                        + (r[8] != null ? " §7" + Views.time((Long) r[8], settings.zone) + " まで"
                        : r[7] != null ? " §7次 " + Views.time((Long) r[7], settings.zone) : ""));
            }
            out.add(co.display() + " の土地 " + have + "/" + settings.maxLeases(co.level(), co.industry()));
            out.addAll(rows);
            if (rows.isEmpty()) {
                out.add("§7ありません。借りる: /company land list → /company land rent <番号>");
            }
            return out;
        });
    }

    /** その区画の契約（info 用）。無ければ null。 */
    public String describe(String world, int x, int z) throws SQLException {
        return st.db.read(c -> {
            Object[] r = st.one(c, "SELECT l.id, l.town_name, l.weekly_rent, l.status, l.ends_at, co.tag, co.name FROM " + blocks + " b JOIN "
                            + leases + " l ON l.id = b.lease_id LEFT JOIN " + st.companies + " co ON co.id = l.company_id"
                            + " WHERE b.world = ? AND b.x = ? AND b.z = ?",
                    rs -> new Object[] {rs.getLong(1), rs.getString(2), rs.getBigDecimal(3), rs.getString(4), (Long) rs.getObject(5),
                            rs.getString(6), rs.getString(7)}, world, x, z);
            if (r == null) {
                return null;
            }
            return "土地 #" + r[0] + " 町 " + r[1] + " 週 " + Money.format((BigDecimal) r[2]) + " " + status((String) r[3])
                    + (r[5] == null ? "" : " §f[" + r[5] + "] " + r[6]) + (r[4] == null ? "" : " §7" + Views.time((Long) r[4], settings.zone) + " まで");
        });
    }

    /** 募集中の区画の場所 [world, x, z, town_uuid]。借りる前に Main で区画の持ち主を確かめるため。募集中でなければ null。 */
    public Object[] offeredPlace(long id) throws SQLException {
        return st.db.read(c -> st.one(c, "SELECT world, x, z, town_uuid FROM " + leases + " WHERE id = ? AND status = 'OFFERED'",
                rs -> new Object[] {rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getString(4)}, id));
    }

    /** 番号から町の UUID（町長の確認用）。 */
    public String townOf(long id) throws SQLException {
        return st.db.read(c -> st.one(c, "SELECT town_uuid FROM " + leases + " WHERE id = ?", rs -> rs.getString(1), id));
    }

    // ------------------------------------------------------------------ 定期処理

    /** 地代の引き落とし・期限の来た契約の終わり。どの台で走ってもよい（町への入金は town_payouts に積む）。 */
    public List<Payout> sweep(long now) throws SQLException {
        List<Long> due = st.db.read(c -> st.list(c, "SELECT id FROM " + leases + " WHERE status IN ('ACTIVE', 'NOTICE')"
                + " AND paid_until <= ? AND (next_try_at IS NULL OR next_try_at <= ?)", rs -> rs.getLong(1), now, now));
        for (long id : due) {
            st.db.tx(c -> {
                Object[] l = row(c, id);
                if (l == null || !("ACTIVE".equals(l[8]) || "NOTICE".equals(l[8])) || (Long) l[9] > now
                        || (l[12] != null && (Long) l[12] > now)) {
                    return null;
                }
                long paidUntil = (Long) l[9];
                long periodEnd = paidUntil + WEEK;
                BigDecimal amount = (BigDecimal) l[7];
                if ("NOTICE".equals(l[8])) {
                    long ends = (Long) l[10];
                    if (ends <= paidUntil) {
                        return null; // 予告の終わりまで払い済み。終わりは下で処理する
                    }
                    if (periodEnd > ends) {
                        // 最後の週は日割り
                        amount = amount.multiply(BigDecimal.valueOf(ends - paidUntil)).divide(BigDecimal.valueOf(WEEK), 2, RoundingMode.DOWN);
                        periodEnd = ends;
                    }
                }
                long companyId = (Long) l[5];
                if (amount.signum() <= 0 || charge(c, companyId, id, l, amount, "地代 #" + id, now)) {
                    st.exec(c, "UPDATE " + leases + " SET paid_until = ?, missed = 0, next_try_at = NULL WHERE id = ?", periodEnd, id);
                    return null;
                }
                int missed = (Integer) l[11] + 1;
                if (missed >= settings.landUnpaidLimit) {
                    grace(c, id, l, now, "地代を " + missed + " 回続けて払えなかったため");
                } else {
                    st.exec(c, "UPDATE " + leases + " SET missed = ?, next_try_at = ? WHERE id = ?", missed, now + settings.landRetryMillis, id);
                    st.noticeOfficers(c, companyId, "土地 #" + id + " の地代 " + Money.format(amount) + " を払えませんでした。"
                            + settings.landUnpaidLimit + " 回続くと契約が終わります。", now);
                }
                return null;
            });
        }
        st.db.tx(c -> {
            for (Long id : st.list(c, "SELECT id FROM " + leases + " WHERE status IN ('NOTICE', 'ENDING', 'GRACE') AND ends_at <= ? FOR UPDATE",
                    rs -> rs.getLong(1), now)) {
                Object[] l = row(c, id);
                end(c, id, "ENDED");
                if (l[5] != null) {
                    st.noticeOfficers(c, (Long) l[5], "土地 #" + id + "（町 " + l[2] + "・" + place(l) + "）の契約が終わりました。", now);
                }
            }
            return null;
        });
        return List.of();
    }

    /** 町が消えた（廃墟・削除）。借り手のいる契約は引き上げ期間へ、出しただけのものは下げる。 */
    public void onTownGone(String townUuid, long now) throws SQLException {
        st.db.tx(c -> {
            for (Long id : st.list(c, "SELECT id FROM " + leases + " WHERE town_uuid = ? AND status IN ('OFFERED', 'ACTIVE', 'NOTICE', 'ENDING')"
                    + " FOR UPDATE", rs -> rs.getLong(1), townUuid)) {
                Object[] l = row(c, id);
                if ("OFFERED".equals(l[8])) {
                    end(c, id, "WITHDRAWN");
                } else {
                    grace(c, id, l, now, "町 " + l[2] + " が無くなったため");
                }
            }
            return null;
        });
    }

    /** 町への入金を拾う（Main）。拾ったものは done にするまで他の台は拾わない。 */
    public List<TownPayout> claimTownPayouts(String server, long now) throws SQLException {
        return st.db.tx(c -> {
            // 拾ったまま10分返ってこない（台が落ちた）。入ったか分からないので、運営の記録に回す
            for (Long id : st.list(c, "SELECT id FROM " + payouts + " WHERE done_at IS NULL AND claimed_at IS NOT NULL AND claimed_at < ? FOR UPDATE",
                    rs -> rs.getLong(1), now - 10 * 60 * 1000L)) {
                st.adminLog(c, null, null, null, "LAND_PAYOUT_FAILED", "町への入金 #" + id + " の結果が返ってこなかった（入ったか確かめる）", now);
                st.exec(c, "UPDATE " + payouts + " SET done_at = ?, result = 'UNKNOWN' WHERE id = ?", now, id);
            }
            List<TownPayout> out = st.list(c, "SELECT p.id, p.lease_id, p.town_uuid, l.world, l.x, l.z, p.amount, p.memo FROM " + payouts + " p JOIN "
                            + leases + " l ON l.id = p.lease_id WHERE p.done_at IS NULL AND p.claimed_at IS NULL ORDER BY p.id LIMIT 50 FOR UPDATE",
                    rs -> new TownPayout(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getInt(5), rs.getInt(6),
                            rs.getBigDecimal(7), rs.getString(8)));
            for (TownPayout p : out) {
                st.exec(c, "UPDATE " + payouts + " SET claimed_at = ?, claimed_by = ? WHERE id = ?", now, server, p.id());
            }
            return out;
        });
    }

    public void finishTownPayout(TownPayout p, String result, long now) throws SQLException {
        st.db.tx(c -> {
            st.exec(c, "UPDATE " + payouts + " SET done_at = ?, result = ? WHERE id = ?", now, result, p.id());
            if (!"OK".equals(result)) {
                st.adminLog(c, null, null, null, "LAND_PAYOUT_FAILED", "町への入金 #" + p.id() + "（土地 #" + p.leaseId() + "・"
                        + p.amount().toPlainString() + "）: " + result, now);
            }
            return null;
        });
    }

    /** 区画を守るための写し。 */
    public Snapshot snapshot() throws SQLException {
        return st.db.read(c -> {
            Map<String, View> byKey = new HashMap<>();
            Set<String> towns = new HashSet<>();
            Set<Long> ids = new HashSet<>();
            // OFFERED（募集中）も入れる。町長が募集中の区画を手放したり住民に渡したりして、借りる前に条件が崩れないように
            for (Object[] r : st.list(c, "SELECT l.id, l.company_id, co.tag, l.status, l.ends_at, l.world, l.x, l.z, l.town_uuid FROM " + leases
                            + " l LEFT JOIN " + st.companies + " co ON co.id = l.company_id"
                            + " WHERE l.status IN ('OFFERED', 'ACTIVE', 'NOTICE', 'ENDING', 'GRACE')",
                    rs -> new Object[] {rs.getLong(1), (Long) rs.getObject(2), rs.getString(3), rs.getString(4), (Long) rs.getObject(5),
                            rs.getString(6), rs.getInt(7), rs.getInt(8), rs.getString(9)})) {
                long companyId = r[1] == null ? 0 : (Long) r[1];
                byKey.put(key((String) r[5], (Integer) r[6], (Integer) r[7]),
                        new View((Long) r[0], companyId, r[2] == null ? "" : (String) r[2], (String) r[3], r[4] == null ? 0 : (Long) r[4]));
                if (companyId > 0) {
                    ids.add(companyId);
                }
                if (!"GRACE".equals(r[3]) && !"OFFERED".equals(r[3])) {
                    towns.add((String) r[8]);
                }
            }
            Map<Long, Set<UUID>> members = new HashMap<>();
            for (long id : ids) {
                Set<UUID> s = new HashSet<>();
                for (net.domcraft.domcompany.model.Member m : st.members(c, id)) {
                    s.add(m.uuid());
                }
                members.put(id, s);
            }
            return new Snapshot(Map.copyOf(byKey), Map.copyOf(members), Set.copyOf(towns));
        });
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 契約の1行（行ロックつき）。並びは
     * 0 id, 1 town_uuid, 2 town_name, 3 world, 4 x, 5 company_id, 6 offered_by, 7 weekly_rent, 8 status,
     * 9 paid_until, 10 ends_at, 11 missed, 12 next_try_at, 13 z。
     */
    private Object[] row(Connection c, long id) throws SQLException {
        return st.one(c, "SELECT id, town_uuid, town_name, world, x, company_id, offered_by, weekly_rent, status, paid_until, ends_at,"
                        + " missed, next_try_at, z FROM " + leases + " WHERE id = ? FOR UPDATE",
                rs -> new Object[] {rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5),
                        (Long) rs.getObject(6), rs.getString(7), rs.getBigDecimal(8), rs.getString(9), (Long) rs.getObject(10),
                        (Long) rs.getObject(11), rs.getInt(12), (Long) rs.getObject(13), rs.getInt(14)}, id);
    }

    private static String place(Object[] l) {
        return l[3] + " ブロック(" + ((Integer) l[4] * 16) + ", " + ((Integer) l[13] * 16) + ")";
    }

    /** 会社口座から地代を引き、消える分を除いて町への入金に積む。足りなければ false。 */
    private boolean charge(Connection c, long companyId, long leaseId, Object[] l, BigDecimal amount, String memo, long now)
            throws SQLException {
        Company co = st.company(c, companyId, true);
        if (co == null || co.dissolved() || co.free(settings.reserveRatio).compareTo(amount) < 0) {
            return false;
        }
        st.moveMoney(c, co, amount.negate(), now, null, LedgerKind.LEASE_RENT, memo + "（町 " + l[2] + "）");
        BigDecimal toTown = amount.multiply(BigDecimal.ONE.subtract(settings.landFeeRate)).setScale(2, RoundingMode.DOWN);
        if (toTown.signum() > 0) {
            st.exec(c, "INSERT INTO " + payouts + " (lease_id, town_uuid, amount, memo, created_at) VALUES (?, ?, ?, ?, ?)",
                    leaseId, l[1], toTown, CompanyStorage.trim(memo + " ← " + co.display(), 100), now);
        }
        return true;
    }

    private void grace(Connection c, long id, Object[] l, long now, String why) throws SQLException {
        long ends = now + settings.landGraceMillis;
        st.exec(c, "UPDATE " + leases + " SET status = 'GRACE', ends_at = ? WHERE id = ?", ends, id);
        if (l[5] != null) {
            st.noticeOfficers(c, (Long) l[5], "土地 #" + id + "（町 " + l[2] + "・" + place(l) + "）の契約は" + why + "終わりました。"
                    + Views.time(ends, settings.zone) + " までは社員だけが入れるので、荷物を引き上げてください。", now);
        }
        st.notice(c, UUID.fromString((String) l[6]), null, "土地 #" + id + " の契約は" + why + "終わりました（"
                + Views.time(ends, settings.zone) + " まで借りていた会社が荷物を引き上げます）。", now);
    }

    private void end(Connection c, long id, String status) throws SQLException {
        st.exec(c, "UPDATE " + leases + " SET status = ?, ends_at = COALESCE(ends_at, ?) WHERE id = ?", status, System.currentTimeMillis(), id);
        st.exec(c, "DELETE FROM " + blocks + " WHERE lease_id = ?", id);
    }

    /** 解散した会社の契約は終わる（区画を町へ返す）。 */
    private void onLiquidate(Connection c, Company co, long now, List<Payout> out) throws SQLException {
        for (Long id : st.list(c, "SELECT id FROM " + leases + " WHERE company_id = ? AND status IN ('ACTIVE', 'NOTICE', 'ENDING', 'GRACE') FOR UPDATE",
                rs -> rs.getLong(1), co.id())) {
            Object[] l = row(c, id);
            end(c, id, "ENDED");
            st.notice(c, UUID.fromString((String) l[6]), null, "土地 #" + id + " を借りていた " + co.display() + " が解散したので、契約が終わりました。", now);
        }
    }

    static String status(String s) {
        return switch (s) {
            case "OFFERED" -> "§a募集中";
            case "ACTIVE" -> "§a契約中";
            case "NOTICE" -> "§e町から解約の予告";
            case "ENDING" -> "§e解約済み（期限まで使える）";
            case "GRACE" -> "§c引き上げ期間";
            case "ENDED" -> "§7終了";
            case "WITHDRAWN" -> "§7取り下げ";
            default -> "§7" + s;
        };
    }
}
