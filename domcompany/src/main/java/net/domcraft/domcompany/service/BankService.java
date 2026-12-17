package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyStatus;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.model.Perm;
import net.domcraft.domcompany.service.CompanyService.Ctx;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 会社口座の DB 側。Vault（本人の財布）との行き来は呼ぶ側がメインスレッドで行う。
 *
 * <pre>
 * 入金: [メイン] 本人から引く → [非同期] credit → 失敗なら [メイン] 本人に戻す
 * 出金: [非同期] debit → [メイン] 本人に入れる → 入らなければ [非同期] refund
 * </pre>
 */
public final class BankService {

    public enum WithdrawKind { IMMEDIATE, PENDING }

    /** debit の結果。PENDING のときはお金は動いていない（大口出金として申請された）。 */
    public record Withdrawal(WithdrawKind kind, long companyId, String display, BigDecimal amount,
                             long pendingId, String day, boolean usedDailyLimit, BigDecimal balanceAfter) {
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final GovernanceService gov;

    public BankService(Settings settings, CompanyStorage st, CompanyService companies, GovernanceService gov) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.gov = gov;
    }

    public String today(long now) {
        return LocalDate.ofInstant(Instant.ofEpochMilli(now), settings.zone).toString();
    }

    /** 入金の下調べ（本人から引く前）。入金先の会社を返す。 */
    public Company checkDeposit(UUID uuid, String tag) throws SQLException {
        Ctx x = companies.view(uuid, tag);
        if (!x.can(Perm.DEPOSIT)) {
            throw new CompanyException(x.rankName(x.me().rank()) + " には入金の権限がありません。");
        }
        return x.co();
    }

    /** 会社口座に入れる。本人からはもう引いてあること。返り値は入金後の残高。 */
    public BigDecimal credit(UUID uuid, long companyId, BigDecimal amount, String memo, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = st.company(c, companyId, true);
            if (co == null || co.dissolved()) {
                throw new CompanyException("その会社はもうありません。");
            }
            Member me = st.member(c, companyId, uuid);
            if (me == null) {
                throw new CompanyException(co.display() + " の社員ではありません。");
            }
            Ctx x = new Ctx(co, me, st.rankSettings(c, companyId));
            if (!x.can(Perm.DEPOSIT)) {
                throw new CompanyException("入金の権限がありません。");
            }
            return st.moveMoney(c, co, amount, now, uuid, LedgerKind.DEPOSIT, memo);
        });
    }

    /**
     * 会社口座から引く。大口（残高の large-withdraw-ratio 超）は役員なら猶予つきの申請にし、お金は動かさない。
     * 幹部以下は1日の上限の中だけ。どちらも「自由に使える額」（預金の保全分を除く）が上限。
     */
    public Withdrawal debit(UUID uuid, String tag, BigDecimal amount, String memo, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, uuid, tag, true);
            Company co = x.co();
            if (!x.can(Perm.WITHDRAW)) {
                throw new CompanyException(x.rankName(x.me().rank()) + " には出金の権限がありません。");
            }
            if (co.suspended(now)) {
                throw new CompanyException(co.display() + " は運営による業務停止中で、出金できません。");
            }
            BigDecimal free = co.free(settings.reserveRatio);
            if (free.compareTo(amount) < 0) {
                throw new CompanyException("自由に使える残高が足りません（" + Money.format(free) + "）。");
            }
            BigDecimal largeLine = co.balance().multiply(settings.largeWithdrawRatio).setScale(2, RoundingMode.DOWN);
            if (amount.compareTo(largeLine) > 0) {
                if (!x.officer()) {
                    throw new CompanyException("残高の " + percent(settings.largeWithdrawRatio) + " を超える出金は、社長・副社長だけが申請できます。");
                }
                long id = gov.request(c, co, x.me(), PendingAction.Kind.LARGE_WITHDRAW, amount.toPlainString(),
                        "大口出金 " + Money.format(amount) + "（" + x.me().name() + " へ）", now);
                return new Withdrawal(WithdrawKind.PENDING, co.id(), co.display(), amount, id, null, false, co.balance());
            }
            String day = today(now);
            boolean usedDaily = false;
            if (!x.officer()) {
                BigDecimal limit = x.setting(x.me().rank()).dailyLimit();
                if (!st.useDailyLimit(c, co.id(), uuid, day, amount, limit)) {
                    BigDecimal used = st.dailyUsed(c, co.id(), uuid, day);
                    throw new CompanyException("1日の出金上限を超えます（今日 " + Money.format(used) + " / 上限 " + Money.format(limit) + "）。");
                }
                usedDaily = true;
            }
            BigDecimal after = st.moveMoney(c, co, amount.negate(), now, uuid, LedgerKind.WITHDRAW, memo);
            return new Withdrawal(WithdrawKind.IMMEDIATE, co.id(), co.display(), amount, 0, day, usedDaily, after);
        });
    }

    /** 本人に振り込めなかった出金を会社口座に戻す。 */
    public void refund(UUID uuid, long companyId, BigDecimal amount, String day, boolean usedDaily, String memo, long now)
            throws SQLException {
        st.db.tx(c -> {
            Company co = st.company(c, companyId, true);
            if (co == null) {
                return null;
            }
            // 解散済みでも口座には戻す（清算の支払いを運営が手で直すときの手がかりになる）
            st.moveMoney(c, co, amount, now, uuid, LedgerKind.REFUND, memo);
            if (usedDaily && day != null) {
                st.refundDailyLimit(c, companyId, uuid, day, amount);
            }
            if (co.status() == CompanyStatus.DISSOLVED) {
                st.adminLog(c, null, companyId, uuid, "REFUND_TO_DISSOLVED", "解散済みの会社へ払い戻し " + amount.toPlainString(), now);
            }
            return null;
        });
    }

    private static String percent(BigDecimal ratio) {
        return ratio.multiply(new BigDecimal(100)).stripTrailingZeros().toPlainString() + "%";
    }
}
