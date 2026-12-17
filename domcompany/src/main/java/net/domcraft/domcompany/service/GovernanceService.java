package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyStatus;
import net.domcraft.domcompany.model.Holder;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.model.Rank;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 重大操作の実行・失踪対策・維持費・清算。Bukkit に触らない（自己試験から直接呼べるように）。
 *
 * <p>どの処理も「会社の行を FOR UPDATE で押さえてから状態を読み直す」ので、
 * 3台の定期処理が同じ会社に同時に来ても、2台目は1台目の結果を見て何もしない。
 * お金を人に渡す処理（清算・大口出金）は DB では会社口座から引くところまでで止め、
 * 実際の振り込みは {@link Payout} として呼んだ側に返す（Vault はメインスレッドで呼ぶため）。
 */
public final class GovernanceService {

    /** 会社口座から人へ渡すお金。refundToCompany が true なら、振り込めなかったとき口座に戻す。 */
    public record Payout(long companyId, UUID to, BigDecimal amount, boolean refundToCompany, String memo) {
    }

    /** 第2段以降の重大操作。実行できなければ理由を返す。 */
    @FunctionalInterface
    public interface PendingHandler {
        String run(Connection c, Company co, PendingAction p, long now, List<Payout> payouts) throws SQLException;
    }

    /** 清算の前に片づけるもの（預金の払い戻し・注文の取り消しなど）。 */
    @FunctionalInterface
    public interface LiquidationHook {
        void beforeDistribution(Connection c, Company co, long now, List<Payout> payouts) throws SQLException;
    }

    /** 残余財産の分け方（法人は株主へ株数で按分）。null なら社長へ。 */
    @FunctionalInterface
    public interface Distributor {
        List<Map.Entry<Holder, BigDecimal>> allocate(Connection c, Company co, BigDecimal amount) throws SQLException;
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final Map<PendingAction.Kind, PendingHandler> handlers = new EnumMap<>(PendingAction.Kind.class);
    private final List<LiquidationHook> hooks = new ArrayList<>();
    private Distributor distributor;

    public GovernanceService(Settings settings, CompanyStorage st) {
        this.settings = settings;
        this.st = st;
    }

    public void register(PendingAction.Kind kind, PendingHandler handler) {
        handlers.put(kind, handler);
    }

    public void addLiquidationHook(LiquidationHook hook) {
        hooks.add(hook);
    }

    public void setDistributor(Distributor distributor) {
        this.distributor = distributor;
    }

    public CompanyStorage storage() {
        return st;
    }

    /** 運営に役員への就任を止められているか。 */
    public boolean officerBanned(Connection c, UUID uuid, long now) throws SQLException {
        Long until = st.one(c, "SELECT until FROM " + st.prefix + "officer_bans WHERE uuid = ?", rs -> rs.getLong(1), uuid);
        return until != null && until > now;
    }

    /** 別の会社の口座に入れる（親子間の送金・配当の受け取りなど）。その会社の行を押さえる。 */
    public void credit(Connection c, long companyId, BigDecimal amount, long now, UUID actor, LedgerKind kind, String memo)
            throws SQLException {
        if (amount.signum() <= 0) {
            return;
        }
        Company target = st.company(c, companyId, true);
        if (target == null) {
            throw new CompanyException("入金先の会社がありません。");
        }
        st.moveMoney(c, target, amount, now, actor, kind, memo);
    }

    /** 自由に使える額から引く。足りなければ CompanyException。 */
    public BigDecimal debitFree(Connection c, long companyId, BigDecimal amount, long now, UUID actor, LedgerKind kind,
                                String memo) throws SQLException {
        Company co = st.company(c, companyId, true);
        if (co.free(settings.reserveRatio).compareTo(amount) < 0) {
            throw new CompanyException(co.display() + " の自由に使える残高が足りません（" + Money.format(co.free(settings.reserveRatio))
                    + " / 必要 " + Money.format(amount) + "）。");
        }
        return st.moveMoney(c, co, amount.negate(), now, actor, kind, memo);
    }

    public Settings settings() {
        return settings;
    }

    /** 社長・副社長、または社長代行。 */
    public static boolean isOfficer(Company co, Member m) {
        return m != null && (m.rank().isOfficer() || m.uuid().equals(co.actingUuid()));
    }

    // ------------------------------------------------------------------ 重大操作

    /** 重大操作を申請する。呼ぶ側が会社の行を押さえ、申請者が役員であることを確かめてから呼ぶ。 */
    public long request(Connection c, Company co, Member actor, PendingAction.Kind kind, String payload, String what,
                        long now) throws SQLException {
        for (PendingAction p : st.pendingOf(c, co.id())) {
            if (p.kind() == kind && p.payload().equals(payload)) {
                throw new CompanyException("同じ申請がすでに猶予中です（#" + p.id() + "）。");
            }
        }
        long executeAt = now + settings.pendingMillis;
        long id = st.insertPending(c, co.id(), kind, payload, actor.uuid(), now, executeAt);
        if (co.listed()) {
            // 上場会社の重大操作は申請した瞬間に全体へ公開する（適時開示）
            st.news(c, co.id(), "DISCLOSURE", "【適時開示】" + co.display() + ": " + what + "（#" + id + "、"
                    + hours(settings.pendingMillis) + "後に実行予定）", now);
        }
        st.noticeAll(c, co.id(), co.display() + " で重大操作が申請されました: " + what + "（#" + id + "、申請 "
                + actor.name() + "）。" + hours(settings.pendingMillis) + "後に実行されます。止めるには /company cancel " + id, now);
        return id;
    }

    /** 猶予中の重大操作を取り消す。社長・副社長・社長代行の誰でも取り消せる。 */
    public PendingAction cancel(UUID actor, long pendingId, long now) throws SQLException {
        return st.db.tx(c -> {
            PendingAction p = st.pending(c, pendingId, true);
            if (p == null) {
                throw new CompanyException("申請 #" + pendingId + " は見つかりません。");
            }
            Company co = st.company(c, p.companyId(), true);
            Member me = st.member(c, p.companyId(), actor);
            if (!isOfficer(co, me)) {
                throw new CompanyException("取り消せるのは、その会社の社長・副社長・社長代行だけです。");
            }
            if (p.status() != PendingAction.Status.PENDING) {
                throw new CompanyException("申請 #" + pendingId + " はもう猶予中ではありません。");
            }
            st.resolvePending(c, pendingId, PendingAction.Status.CANCELLED, actor, "取り消し: " + me.name());
            st.noticeAll(c, co.id(), co.display() + " の申請 #" + pendingId + "（" + p.kind().label() + "）は "
                    + me.name() + " が取り消しました。", now);
            return p;
        });
    }

    /** 期限を過ぎた重大操作を1件実行する。他の台が先に実行していれば何もしない。 */
    public List<Payout> executePending(long pendingId, long now) throws SQLException {
        return st.db.tx(c -> {
            List<Payout> payouts = new ArrayList<>();
            PendingAction p = st.pending(c, pendingId, true);
            if (p == null || p.status() != PendingAction.Status.PENDING || p.executeAt() > now) {
                return payouts;
            }
            Company co = st.company(c, p.companyId(), true);
            if (co == null || co.dissolved()) {
                st.resolvePending(c, p.id(), PendingAction.Status.CANCELLED, null, "会社が解散済み");
                return payouts;
            }
            String failure = runPending(c, co, p, now, payouts);
            if (failure == null) {
                st.resolvePending(c, p.id(), PendingAction.Status.DONE, null, null);
            } else {
                st.resolvePending(c, p.id(), PendingAction.Status.FAILED, null, failure);
                st.noticeOfficers(c, co.id(), co.display() + " の申請 #" + p.id() + "（" + p.kind().label()
                        + "）は実行できませんでした: " + failure, now);
            }
            return payouts;
        });
    }

    /** 実行できなければ理由を返す。 */
    private String runPending(Connection c, Company co, PendingAction p, long now, List<Payout> payouts)
            throws SQLException {
        switch (p.kind()) {
            case DISBAND -> {
                payouts.addAll(liquidate(c, co, now, "社長・副社長の申請による解散"));
                return null;
            }
            case TRANSFER_PRESIDENT -> {
                Member target = st.member(c, co.id(), UUID.fromString(p.payload()));
                if (target == null) {
                    return "相手がもう在籍していません";
                }
                if (target.rank() == Rank.PRESIDENT) {
                    return "相手はすでに社長です";
                }
                if (officerBanned(c, target.uuid(), now)) {
                    return "相手は役員欠格中です";
                }
                transferPresident(c, co, target, now, "申請 #" + p.id());
                return null;
            }
            case APPOINT_VICE -> {
                Member target = st.member(c, co.id(), UUID.fromString(p.payload()));
                if (target == null) {
                    return "相手がもう在籍していません";
                }
                if (target.rank().isOfficer()) {
                    return "相手はすでに社長か副社長です";
                }
                if (officerBanned(c, target.uuid(), now)) {
                    return "相手は役員欠格中です";
                }
                if (st.countRank(c, co.id(), Rank.VICE) >= settings.viceMax) {
                    return "副社長が上限（" + settings.viceMax + "人）に達しています";
                }
                st.setRank(c, co.id(), target.uuid(), Rank.VICE);
                st.noticeAll(c, co.id(), co.display() + " で " + target.name() + " が副社長になりました。", now);
                return null;
            }
            case DISMISS_VICE -> {
                Member target = st.member(c, co.id(), UUID.fromString(p.payload()));
                if (target == null) {
                    return "相手がもう在籍していません";
                }
                if (target.rank() != Rank.VICE) {
                    return "相手は副社長ではありません";
                }
                st.setRank(c, co.id(), target.uuid(), Rank.EXECUTIVE);
                st.noticeAll(c, co.id(), co.display() + " で " + target.name() + " が副社長を解任され、幹部になりました。", now);
                return null;
            }
            case LARGE_WITHDRAW -> {
                BigDecimal amount = new BigDecimal(p.payload());
                Member requester = p.requestedBy() == null ? null : st.member(c, co.id(), p.requestedBy());
                if (requester == null) {
                    return "申請者がもう在籍していません";
                }
                if (co.suspended(now)) {
                    return "業務停止中です";
                }
                if (co.free(settings.reserveRatio).compareTo(amount) < 0) {
                    return "自由に使える残高が足りません";
                }
                st.moveMoney(c, co, amount.negate(), now, requester.uuid(), LedgerKind.WITHDRAW, "大口出金（申請 #" + p.id() + "）");
                payouts.add(new Payout(co.id(), requester.uuid(), amount, true, "大口出金（申請 #" + p.id() + "）"));
                st.noticeAll(c, co.id(), co.display() + " の大口出金 #" + p.id() + "（" + Money.format(amount) + "）を "
                        + requester.name() + " に支払いました。", now);
                return null;
            }
            default -> {
                PendingHandler h = handlers.get(p.kind());
                return h == null ? "未対応の申請です" : h.run(c, co, p, now, payouts);
            }
        }
    }

    /** 社長を交代する。元の社長は副社長に空きがあれば副社長、なければ幹部になる。 */
    public void transferPresident(Connection c, Company co, Member next, long now, String reason) throws SQLException {
        Member current = null;
        for (Member m : st.members(c, co.id())) {
            if (m.rank() == Rank.PRESIDENT) {
                current = m;
            }
        }
        st.setRank(c, co.id(), next.uuid(), Rank.PRESIDENT);
        if (current != null && !current.uuid().equals(next.uuid())) {
            Rank demoted = st.countRank(c, co.id(), Rank.VICE) < settings.viceMax ? Rank.VICE : Rank.EXECUTIVE;
            st.setRank(c, co.id(), current.uuid(), demoted);
        }
        st.exec(c, "UPDATE " + st.companies + " SET acting_uuid = NULL WHERE id = ?", co.id());
        String text = co.display() + " の社長が " + (current == null ? "?" : current.name()) + " から "
                + next.name() + " に交代しました（" + reason + "）。";
        st.noticeAll(c, co.id(), text, now);
        st.news(c, co.id(), "PRESIDENT", text, now);
    }

    // ------------------------------------------------------------------ 失踪対策

    /** 社長の不在を見て、社長代行を立てる・外す、または社長を交代する。 */
    public void checkAbsence(long companyId, long now) throws SQLException {
        st.db.tx(c -> {
            Company co = st.company(c, companyId, true);
            if (co == null || co.dissolved()) {
                return null;
            }
            List<Member> ms = st.members(c, companyId);
            Member president = ms.stream().filter(m -> m.rank() == Rank.PRESIDENT).findFirst().orElse(null);
            if (president == null) {
                return null;
            }
            long absent = now - president.lastSeen();
            if (absent >= settings.transferMillis) {
                Member candidate = candidate(ms, now);
                if (candidate != null) {
                    transferPresident(c, co, candidate, now, "社長が " + days(absent) + "日ログインしていないため");
                }
                return null;
            }
            if (absent >= settings.actingMillis) {
                Member candidate = candidate(ms, now);
                UUID want = candidate == null ? null : candidate.uuid();
                if (!Objects.equals(want, co.actingUuid())) {
                    st.exec(c, "UPDATE " + st.companies + " SET acting_uuid = ? WHERE id = ?", want, companyId);
                    if (candidate != null) {
                        st.noticeAll(c, companyId, co.display() + " の社長 " + president.name() + " が " + days(absent)
                                + "日ログインしていないため、" + candidate.name() + " が社長代行になりました。", now);
                    }
                }
                return null;
            }
            if (co.actingUuid() != null) {
                st.exec(c, "UPDATE " + st.companies + " SET acting_uuid = NULL WHERE id = ?", companyId);
                st.noticeAll(c, companyId, co.display() + " の社長 " + president.name() + " が戻ったので、社長代行を終えました。", now);
            }
            return null;
        });
    }

    /** 代行・交代の候補。副社長 → 幹部 → 平社員の順、同じ階級なら在籍の長い人。最近ログインしている人だけ。 */
    private Member candidate(List<Member> ms, long now) {
        return ms.stream()
                .filter(m -> m.rank() != Rank.PRESIDENT && m.rank() != Rank.TRAINEE)
                .filter(m -> now - m.lastSeen() < settings.actingMillis)
                .filter(m -> !bannedQuiet(m.uuid(), now))
                .min(Comparator.comparingInt((Member m) -> m.rank().ordinal()).thenComparingLong(Member::joinedAt))
                .orElse(null);
    }

    // ------------------------------------------------------------------ 維持費

    /** 期限が来ていれば維持費を1回分徴収する。清算に至ったら支払いを返す。 */
    public List<Payout> chargeFee(long companyId, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = st.company(c, companyId, true);
            if (co == null || co.dissolved() || co.nextFeeAt() > now) {
                return List.of();
            }
            BigDecimal fee = settings.weeklyFee(co.level(), co.industry());
            long next = co.nextFeeAt() + settings.feeIntervalMillis;
            if (co.free(settings.reserveRatio).compareTo(fee) >= 0) {
                if (fee.signum() > 0) {
                    st.moveMoney(c, co, fee.negate(), now, null, LedgerKind.FEE, "維持費（Lv" + co.level() + "・" + co.industry().label() + "）");
                }
                st.exec(c, "UPDATE " + st.companies + " SET next_fee_at = ?, unpaid_count = 0, status = 'ACTIVE' WHERE id = ?",
                        next, companyId);
                if (co.status() == CompanyStatus.DORMANT) {
                    st.noticeAll(c, companyId, co.display() + " は維持費を払えたので、休眠が解けました。", now);
                }
                return List.of();
            }
            int unpaid = co.unpaidCount() + 1;
            st.exec(c, "UPDATE " + st.companies + " SET next_fee_at = ?, unpaid_count = ? WHERE id = ?", next, unpaid, companyId);
            if (unpaid >= settings.liquidateAfter) {
                Company fresh = st.company(c, companyId, true);
                return liquidate(c, fresh, now, "維持費を " + unpaid + " 回払えなかったため");
            }
            if (unpaid >= settings.dormantAfter && co.status() == CompanyStatus.ACTIVE) {
                st.exec(c, "UPDATE " + st.companies + " SET status = 'DORMANT' WHERE id = ?", companyId);
                st.noticeAll(c, companyId, co.display() + " は維持費を " + unpaid + " 回払えなかったので休眠になりました。"
                        + "入金して次の維持費を払えれば戻ります。あと " + (settings.liquidateAfter - unpaid) + " 回で清算されます。", now);
                st.news(c, companyId, "DORMANT", co.display() + " が休眠になりました。", now);
                return List.of();
            }
            st.noticeAll(c, companyId, co.display() + " は維持費 " + Money.format(fee) + " を払えませんでした（" + unpaid
                    + " 回目）。" + settings.dormantAfter + " 回で休眠、" + settings.liquidateAfter + " 回で清算です。", now);
            return List.of();
        });
    }

    // ------------------------------------------------------------------ 清算

    /**
     * 会社を清算する（解散・維持費切れ・運営の解散命令で共通）。呼ぶ側が会社の行を押さえていること。
     * すでに解散済みなら何もしない。
     *
     * <ol>
     *   <li>各サービスの片づけ（預金者への返済・注文や申し込みの取り消し・保有株の処理・貸付）</li>
     *   <li>残った残高を分ける: 法人は株主へ株数で按分（自己株式を除く）、個人事業は社長へ</li>
     * </ol>
     * 人へのお金は Payout で返す。会社へのお金はこの中で口座に入れる。
     */
    public List<Payout> liquidate(Connection c, Company co, long now, String reason) throws SQLException {
        List<Payout> payouts = new ArrayList<>();
        Company fresh = st.company(c, co.id(), true);
        if (fresh == null || fresh.dissolved()) {
            return payouts;
        }
        List<Member> ms = st.members(c, fresh.id());
        Member president = ms.stream().filter(m -> m.rank() == Rank.PRESIDENT).findFirst().orElse(null);
        for (LiquidationHook h : hooks) {
            h.beforeDistribution(c, fresh, now, payouts);
        }
        fresh = st.company(c, co.id(), true);
        BigDecimal amount = fresh.balance();
        StringBuilder where = new StringBuilder();
        if (amount.signum() > 0) {
            st.moveMoney(c, fresh, amount.negate(), now, null, LedgerKind.LIQUIDATION, reason);
            List<Map.Entry<Holder, BigDecimal>> plan = fresh.isCorporation() && distributor != null
                    ? distributor.allocate(c, fresh, amount) : null;
            if (plan == null || plan.isEmpty()) {
                if (president != null) {
                    payouts.add(new Payout(fresh.id(), president.uuid(), amount, false, "清算（" + fresh.display() + "）"));
                    where.append("残高 ").append(Money.format(amount)).append(" は社長 ").append(president.name()).append(" に支払われます。");
                }
            } else {
                for (Map.Entry<Holder, BigDecimal> e : plan) {
                    if (e.getValue().signum() <= 0) {
                        continue;
                    }
                    if (e.getKey().isPlayer()) {
                        payouts.add(new Payout(fresh.id(), e.getKey().player(), e.getValue(), false,
                                "残余財産の分配（" + fresh.display() + "）"));
                    } else if (e.getKey().company() != fresh.id()) {
                        credit(c, e.getKey().company(), e.getValue(), now, null, LedgerKind.LIQUIDATION,
                                "残余財産の分配（" + fresh.display() + "）");
                    }
                }
                where.append("残高 ").append(Money.format(amount)).append(" は株主に持ち株数で分配されます。");
            }
        }
        String text = fresh.display() + " は解散しました（" + reason + "）。" + where;
        st.noticeAll(c, fresh.id(), text, now);
        st.news(c, fresh.id(), "DISSOLVE", text, now);
        for (Member m : ms) {
            st.leaveCount(c, m.uuid(), fresh.id());
        }
        st.exec(c, "DELETE FROM " + st.members + " WHERE company_id = ?", fresh.id());
        st.exec(c, "DELETE FROM " + st.invites + " WHERE company_id = ?", fresh.id());
        st.cancelAllPending(c, fresh.id(), "解散");
        // 名前とタグを空ける（同じ名前で作り直せるように）。表示用の記録は官報に残っている
        st.exec(c, "UPDATE " + st.companies + " SET status = 'DISSOLVED', dissolved_at = ?, acting_uuid = NULL, listed = 0,"
                + " name = CONCAT(LEFT(name, 30), '#', id), tag = CONCAT(tag, '#', id) WHERE id = ?", now, fresh.id());
        return payouts;
    }

    private boolean bannedQuiet(UUID uuid, long now) {
        try {
            return st.db.read(c -> officerBanned(c, uuid, now));
        } catch (SQLException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 表示用

    static String hours(long millis) {
        long h = millis / Settings.HOUR;
        return h + "時間";
    }

    static long days(long millis) {
        return millis / Settings.DAY;
    }
}
