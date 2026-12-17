package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.command.Views;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyStatus;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.model.Rank;
import net.domcraft.domcompany.service.CompanyService.Ctx;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 給与（固定給）と賞与、プレイ時間の記録。
 *
 * <ul>
 *   <li>周期は会社ごとに 日／週／月</li>
 *   <li>その期間のプレイ時間が下限に満たない人には払わない（放置・サブ垢対策）</li>
 *   <li>残高が足りないときは 見習い → 平社員 → 幹部 → 副社長 → 社長 の順に払い、払えなかった分は未払いとして残す</li>
 *   <li>未払いが続くと新規採用が止まる（会社の法律の「給与の未払い」）</li>
 * </ul>
 */
public final class PayrollService {

    public enum Cycle {
        DAILY("毎日"), WEEKLY("毎週"), MONTHLY("毎月");

        private final String label;

        Cycle(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        static Cycle parse(String s) {
            return switch (s.toLowerCase(Locale.ROOT)) {
                case "daily", "日", "毎日", "日給" -> DAILY;
                case "weekly", "週", "毎週", "週給" -> WEEKLY;
                case "monthly", "月", "毎月", "月給" -> MONTHLY;
                default -> throw new CompanyException("周期は daily / weekly / monthly のどれかです。");
            };
        }
    }

    public record Config(Cycle cycle, Long nextRunAt, int minMinutes, boolean enabled) {
    }

    /** 給与・賞与の支払い結果。 */
    public record Outcome(String message, List<Payout> payouts) {
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final GovernanceService gov;
    private final String payroll;
    private final String salaries;
    private final String payslips;
    private final String activity;

    public PayrollService(Settings settings, CompanyStorage st, CompanyService companies, GovernanceService gov) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.gov = gov;
        this.payroll = st.prefix + "payroll";
        this.salaries = st.prefix + "salaries";
        this.payslips = st.prefix + "payslips";
        this.activity = st.prefix + "activity";
        gov.register(PendingAction.Kind.BONUS, (c, co, p, now, payouts) -> {
            String[] parts = p.payload().split("\\|", 3);
            try {
                Outcome o = payBonus(c, co, p.requestedBy(), parts[0], new BigDecimal(parts[1]), parts.length > 2 ? parts[2] : "", now);
                payouts.addAll(o.payouts());
                return null;
            } catch (CompanyException e) {
                return e.getMessage();
            }
        });
    }

    // ------------------------------------------------------------------ プレイ時間

    public String day(long at) {
        return LocalDate.ofInstant(Instant.ofEpochMilli(at), settings.zone).toString();
    }

    /** この台にいる人のプレイ時間を足す（5分ごとに呼ぶ）。 */
    public void addActivity(List<UUID> online, int minutes, long now) throws SQLException {
        if (online.isEmpty()) {
            return;
        }
        String d = day(now);
        st.db.tx(c -> {
            for (UUID u : online) {
                st.exec(c, "INSERT INTO " + activity + " (uuid, day, minutes) VALUES (?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE minutes = minutes + VALUES(minutes)", u, d, minutes);
            }
            return null;
        });
    }

    public int minutes(Connection c, UUID uuid, long from, long to) throws SQLException {
        Integer n = st.one(c, "SELECT COALESCE(SUM(minutes), 0) FROM " + activity + " WHERE uuid = ? AND day >= ? AND day < ?",
                rs -> rs.getInt(1), uuid, day(from), day(to));
        return n == null ? 0 : n;
    }

    // ------------------------------------------------------------------ 設定

    public Config config(Connection c, long companyId) throws SQLException {
        Config cfg = st.one(c, "SELECT * FROM " + payroll + " WHERE company_id = ?",
                rs -> {
                    long next = rs.getLong("next_run_at");
                    return new Config(Cycle.valueOf(rs.getString("cycle")), rs.wasNull() ? null : next,
                            settings.defaultMinPlayMinutes, rs.getInt("enabled") != 0);
                }, companyId);
        return cfg != null ? cfg : new Config(Cycle.WEEKLY, null, settings.defaultMinPlayMinutes, false);
    }

    private void ensure(Connection c, long companyId) throws SQLException {
        st.exec(c, "INSERT IGNORE INTO " + payroll + " (company_id, cycle, min_minutes, enabled) VALUES (?, 'WEEKLY', ?, 0)",
                companyId, settings.defaultMinPlayMinutes);
    }

    long nextAfter(long from, Cycle cycle) {
        return switch (cycle) {
            case DAILY -> from + Settings.DAY;
            case WEEKLY -> from + 7 * Settings.DAY;
            case MONTHLY -> ZonedDateTime.ofInstant(Instant.ofEpochMilli(from), settings.zone).plusMonths(1).toInstant().toEpochMilli();
        };
    }

    public String configure(UUID actor, String tag, String field, String value, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            requireOfficer(x);
            ensure(c, x.co().id());
            Config cur = config(c, x.co().id());
            switch (field.toLowerCase(Locale.ROOT)) {
                case "cycle", "周期" -> {
                    Cycle cy = Cycle.parse(value);
                    long next = nextAfter(now, cy);
                    st.exec(c, "UPDATE " + payroll + " SET cycle = ?, next_run_at = ? WHERE company_id = ?", cy, next, x.co().id());
                    return "給与の周期を " + cy.label() + " にしました（次の支給 " + Views.time(next, settings.zone) + "）。";
                }
                case "on" -> {
                    long next = cur.nextRunAt() != null && cur.nextRunAt() > now ? cur.nextRunAt() : nextAfter(now, cur.cycle());
                    st.exec(c, "UPDATE " + payroll + " SET enabled = 1, next_run_at = ? WHERE company_id = ?", next, x.co().id());
                    return "給与の自動支給を始めました（" + cur.cycle().label() + "、次 " + Views.time(next, settings.zone) + "）。";
                }
                case "off" -> {
                    st.exec(c, "UPDATE " + payroll + " SET enabled = 0 WHERE company_id = ?", x.co().id());
                    return "給与の自動支給を止めました。";
                }
                default -> throw new CompanyException("使い方: /company salary cycle <daily|weekly|monthly> | on | off");
            }
        });
    }

    /** target は階級名か、プレイヤー名。0 で消す。 */
    public String setSalary(UUID actor, String tag, String target, BigDecimal amount) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            requireOfficer(x);
            String key;
            String label;
            Rank r = Rank.parse(target);
            if (r != null) {
                key = "R:" + r.name();
                label = x.rankName(r);
            } else {
                CompanyStorage.PlayerRow p = st.playerByName(c, target);
                if (p == null || st.member(c, x.co().id(), p.uuid()) == null) {
                    throw new CompanyException(target + " は階級名でも社員でもありません。");
                }
                key = "P:" + p.uuid();
                label = p.name() + "（個人）";
            }
            if (amount.signum() == 0) {
                st.exec(c, "DELETE FROM " + salaries + " WHERE company_id = ? AND target = ?", x.co().id(), key);
                return label + " の給与を消しました。";
            }
            st.exec(c, "INSERT INTO " + salaries + " (company_id, target, amount) VALUES (?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE amount = VALUES(amount)", x.co().id(), key, amount);
            return label + " の給与を 1回 " + Money.format(amount) + " にしました。";
        });
    }

    private Map<String, BigDecimal> salaryTable(Connection c, long companyId) throws SQLException {
        Map<String, BigDecimal> out = new java.util.HashMap<>();
        for (Object[] r : st.list(c, "SELECT target, amount FROM " + salaries + " WHERE company_id = ?",
                rs -> new Object[] {rs.getString(1), rs.getBigDecimal(2)}, companyId)) {
            out.put((String) r[0], (BigDecimal) r[1]);
        }
        return out;
    }

    private static BigDecimal salaryOf(Map<String, BigDecimal> table, Member m) {
        BigDecimal personal = table.get("P:" + m.uuid());
        if (personal != null) {
            return personal;
        }
        return table.getOrDefault("R:" + m.rank().name(), BigDecimal.ZERO);
    }

    public List<String> show(UUID uuid, String tag, long now) throws SQLException {
        return st.db.read(c -> {
            Ctx x = companies.ctx(c, uuid, tag, false);
            Config cfg = config(c, x.co().id());
            Map<String, BigDecimal> table = salaryTable(c, x.co().id());
            List<String> out = new ArrayList<>();
            out.add(x.co().display() + " の給与");
            out.add("§7自動支給: §f" + (cfg.enabled() ? "あり（" + cfg.cycle().label() + "）" : "なし")
                    + (cfg.enabled() && cfg.nextRunAt() != null ? " §7次 " + Views.time(cfg.nextRunAt(), settings.zone) : ""));
            out.add("§7支給条件: §f期間中に " + cfg.minMinutes() + " 分以上プレイ");
            for (Rank r : Rank.values()) {
                BigDecimal a = table.get("R:" + r.name());
                if (a != null) {
                    out.add("§f" + x.rankName(r) + " §a" + Money.format(a));
                }
            }
            for (Map.Entry<String, BigDecimal> e : table.entrySet()) {
                if (e.getKey().startsWith("P:")) {
                    CompanyStorage.PlayerRow p = st.player(c, UUID.fromString(e.getKey().substring(2)), false);
                    out.add("§f" + (p == null ? "?" : p.name()) + "（個人） §a" + Money.format(e.getValue()));
                }
            }
            if (x.co().payrollStreak() > 0) {
                out.add("§c未払いが " + x.co().payrollStreak() + " 回続いています" + (x.co().payrollStreak() >= settings.hiringBlockAfterUnpaid
                        ? "（新規採用が止まっています）" : ""));
            }
            out.add("§7設定（社長・副社長）: /company salary set <階級|名前> <金額> | cycle <daily|weekly|monthly> | on | off");
            return out;
        });
    }

    // ------------------------------------------------------------------ 支給

    /** 期限が来た会社の給与を払う。3台が同時に来ても、会社の行を押さえて next_run_at を見直すので1回だけ。 */
    public List<Payout> runDue(long now) throws SQLException {
        List<Payout> out = new ArrayList<>();
        List<Long> due = st.db.read(c -> st.list(c, "SELECT company_id FROM " + payroll
                + " WHERE enabled = 1 AND next_run_at IS NOT NULL AND next_run_at <= ?", rs -> rs.getLong(1), now));
        for (long id : due) {
            out.addAll(st.db.tx(c -> runOne(c, id, now)));
        }
        return out;
    }

    private List<Payout> runOne(Connection c, long companyId, long now) throws SQLException {
        List<Payout> payouts = new ArrayList<>();
        Company co = st.company(c, companyId, true);
        Config cfg = config(c, companyId);
        if (co == null || co.dissolved() || !cfg.enabled() || cfg.nextRunAt() == null || cfg.nextRunAt() > now) {
            return payouts;
        }
        long end = cfg.nextRunAt();
        long start = switch (cfg.cycle()) {
            case DAILY -> end - Settings.DAY;
            case WEEKLY -> end - 7 * Settings.DAY;
            case MONTHLY -> ZonedDateTime.ofInstant(Instant.ofEpochMilli(end), settings.zone).minusMonths(1).toInstant().toEpochMilli();
        };
        String period = day(start) + "〜" + day(end - 1);
        st.exec(c, "UPDATE " + payroll + " SET next_run_at = ? WHERE company_id = ?", nextAfter(end, cfg.cycle()), companyId);
        if (co.status() == CompanyStatus.DORMANT) {
            st.noticeOfficers(c, companyId, co.display() + " は休眠中なので、給与（" + period + "）を払いませんでした。", now);
            return payouts;
        }
        Map<String, BigDecimal> table = salaryTable(c, companyId);
        List<Member> ms = new ArrayList<>(st.members(c, companyId));
        // 下の階級から払う（社長・副社長は最後）
        ms.sort(Comparator.comparingInt((Member m) -> -m.rank().ordinal()).thenComparingLong(Member::joinedAt));
        boolean unpaid = false;
        BigDecimal total = BigDecimal.ZERO;
        for (Member m : ms) {
            BigDecimal amount = salaryOf(table, m);
            if (amount.signum() <= 0) {
                continue;
            }
            int played = minutes(c, m.uuid(), start, end);
            if (played < cfg.minMinutes()) {
                slip(c, companyId, m.uuid(), period, amount, "SKIPPED", "プレイ " + played + "/" + cfg.minMinutes() + " 分", now);
                st.notice(c, m.uuid(), companyId, co.display() + " の給与（" + period + "）は、プレイ時間が " + played + " 分で条件（"
                        + cfg.minMinutes() + " 分）に届かなかったので支給されませんでした。", now);
                continue;
            }
            Company fresh = st.company(c, companyId, true);
            if (fresh.free(settings.reserveRatio).compareTo(amount) < 0) {
                unpaid = true;
                slip(c, companyId, m.uuid(), period, amount, "UNPAID", "会社の残高不足", now);
                st.notice(c, m.uuid(), companyId, co.display() + " の給与 " + Money.format(amount) + "（" + period
                        + "）は会社の残高が足りず未払いです。", now);
                continue;
            }
            st.moveMoney(c, fresh, amount.negate(), now, m.uuid(), LedgerKind.SALARY, "給与 " + period + " " + m.name());
            payouts.add(new Payout(companyId, m.uuid(), amount, true, "給与（" + co.display() + " " + period + "）"));
            slip(c, companyId, m.uuid(), period, amount, "PAID", null, now);
            st.notice(c, m.uuid(), companyId, co.display() + " から給与 " + Money.format(amount) + "（" + period + "）が支給されました。", now);
            total = total.add(amount);
        }
        int streak = unpaid ? co.payrollStreak() + 1 : 0;
        st.exec(c, "UPDATE " + st.companies + " SET payroll_streak = ? WHERE id = ?", streak, companyId);
        if (unpaid) {
            st.noticeOfficers(c, companyId, co.display() + " の給与に未払いが出ました（" + streak + " 回連続）。"
                    + (streak >= settings.hiringBlockAfterUnpaid ? "新規採用が止まっています。" : ""), now);
            if (streak == settings.hiringBlockAfterUnpaid) {
                st.adminLog(c, null, companyId, null, "PAYROLL_UNPAID", "給与の未払いが " + streak + " 回連続", now);
                st.news(c, companyId, "PAYROLL", co.display() + " は給与の未払いが続いているため、新規採用が止まりました。", now);
            }
        }
        return payouts;
    }

    private void slip(Connection c, long companyId, UUID uuid, String period, BigDecimal amount, String status, String note,
                      long now) throws SQLException {
        st.exec(c, "INSERT INTO " + payslips + " (company_id, uuid, period, at, amount, status, note) VALUES (?, ?, ?, ?, ?, ?, ?)",
                companyId, uuid, period, now, amount, status, note);
    }

    public List<String> payslips(UUID uuid, int page) throws SQLException {
        return st.db.read(c -> {
            List<String> out = new ArrayList<>();
            out.add("給与明細（" + page + " ページ目）");
            out.addAll(st.list(c, "SELECT s.*, co.tag FROM " + payslips + " s JOIN " + st.companies + " co ON co.id = s.company_id"
                            + " WHERE s.uuid = ? ORDER BY s.id DESC LIMIT 10 OFFSET ?",
                    rs -> "§7" + Views.time(rs.getLong("at"), settings.zone) + " §f[" + rs.getString("tag") + "] "
                            + rs.getString("period") + " " + Money.format(rs.getBigDecimal("amount")) + " "
                            + switch (rs.getString("status")) {
                                case "PAID" -> "§a支給";
                                case "BONUS" -> "§a賞与";
                                case "UNPAID" -> "§c未払い";
                                default -> "§7不支給（" + rs.getString("note") + "）";
                            }, uuid, (page - 1) * 10));
            return out;
        });
    }

    /** 新規採用が止まっているか（招待・入社で見る）。 */
    public boolean hiringBlocked(Company co) {
        return co.payrollStreak() >= settings.hiringBlockAfterUnpaid;
    }

    // ------------------------------------------------------------------ 賞与

    /** spec は all / 階級名 / プレイヤー名。合計が大口の線を超えると24時間の猶予つきの申請になる。 */
    public Outcome bonus(UUID actor, String tag, String spec, BigDecimal each, String memo, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            requireOfficer(x);
            if (x.co().suspended(now) || x.co().status() == CompanyStatus.DORMANT) {
                throw new CompanyException("休眠中・業務停止中は賞与を出せません。");
            }
            List<Member> to = recipients(c, x.co(), spec);
            BigDecimal total = each.multiply(BigDecimal.valueOf(to.size()));
            BigDecimal line = x.co().balance().multiply(settings.largeWithdrawRatio).setScale(2, RoundingMode.DOWN);
            if (total.compareTo(line) > 0) {
                long id = gov.request(c, x.co(), x.me(), PendingAction.Kind.BONUS, spec + "|" + each.toPlainString() + "|"
                        + (memo == null ? "" : memo), "賞与 " + to.size() + "人 × " + Money.format(each), now);
                return new Outcome("合計 " + Money.format(total) + " は大口なので、賞与を申請しました（#" + id + "、"
                        + GovernanceService.hours(settings.pendingMillis) + "後）。", List.of());
            }
            return payBonus(c, x.co(), actor, spec, each, memo, now);
        });
    }

    private Outcome payBonus(Connection c, Company co, UUID actor, String spec, BigDecimal each, String memo, long now)
            throws SQLException {
        List<Member> to = recipients(c, co, spec);
        BigDecimal total = each.multiply(BigDecimal.valueOf(to.size()));
        Company fresh = st.company(c, co.id(), true);
        if (fresh.free(settings.reserveRatio).compareTo(total) < 0) {
            throw new CompanyException("自由に使える残高が足りません（必要 " + Money.format(total) + "）。");
        }
        List<Payout> payouts = new ArrayList<>();
        for (Member m : to) {
            fresh = st.company(c, co.id(), true);
            st.moveMoney(c, fresh, each.negate(), now, actor, LedgerKind.BONUS, "賞与 " + m.name() + (memo == null || memo.isEmpty() ? "" : " " + memo));
            payouts.add(new Payout(co.id(), m.uuid(), each, true, "賞与（" + co.display() + "）"));
            slip(c, co.id(), m.uuid(), "賞与" + (memo == null || memo.isEmpty() ? "" : " " + memo), each, "BONUS", null, now);
            st.notice(c, m.uuid(), co.id(), co.display() + " から賞与 " + Money.format(each) + " が支給されました。"
                    + (memo == null || memo.isEmpty() ? "" : "「" + memo + "」"), now);
        }
        return new Outcome(to.size() + " 人に賞与 " + Money.format(each) + " ずつ（合計 " + Money.format(total) + "）を支給しました。", payouts);
    }

    private List<Member> recipients(Connection c, Company co, String spec) throws SQLException {
        List<Member> all = st.members(c, co.id());
        if (spec.equalsIgnoreCase("all") || spec.equals("全員")) {
            return all;
        }
        Rank r = Rank.parse(spec);
        List<Member> out = new ArrayList<>();
        for (Member m : all) {
            if (r != null ? m.rank() == r : m.name().equalsIgnoreCase(spec)) {
                out.add(m);
            }
        }
        if (out.isEmpty()) {
            throw new CompanyException(spec + " に当たる社員がいません（all / 階級名 / 名前）。");
        }
        return out;
    }

    private static void requireOfficer(Ctx x) {
        if (!x.officer()) {
            throw new CompanyException("給与・賞与は社長・副社長だけが扱えます。");
        }
    }

}
