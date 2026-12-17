package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.loan.RepayMode;
import net.domcraft.domcompany.loan.LoanTerms;
import net.domcraft.domcompany.loan.ContractBook;
import net.domcraft.domcompany.integration.MailboxBridge;
import net.domcraft.domcompany.command.Views;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyStatus;
import net.domcraft.domcompany.model.Holder;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.service.CompanyService.Ctx;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 金融業（法人の金融業だけ）。預金と貸付。
 *
 * <ul>
 *   <li>預金: 誰でも預けられる。利率は会社が決める（上限は鯖全体の設定）。預金残高の保全割合は会社が引き出せない</li>
 *   <li>利息は元本に足す（会社の自由に使える額から）。払えなければ払わず、運営に記録が残る</li>
 *   <li>払い戻しは保全分も使って応じる。それでも足りなければ断り、運営に記録が残る（取り付け）</li>
 *   <li>清算では預金者への返済が最優先</li>
 *   <li>貸付: 契約書への同意後に実行。間隔ごとの自動返済と、貸し倒れ後の担保・資産・保証人からの回収</li>
 * </ul>
 */
public final class FinanceService {

    /** プレイヤーからの返済の取り立て（メインスレッドで Vault から引く）。mark は取り立てごとの印（collecting_at の値）。 */
    public record Collection(long loanId, long lender, UUID borrower, BigDecimal amount, long mark) {
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final GovernanceService gov;
    private final StockService stocks;
    private final String deposits;
    private final String loans;
    private final String requests;
    private DebtService debts;
    private MailboxBridge mailbox = new MailboxBridge();
    public DebtService debts() { return debts; }
    public void setMailbox(MailboxBridge mailbox) { this.mailbox = mailbox; }

    public FinanceService(Settings settings, CompanyStorage st, CompanyService companies, GovernanceService gov, StockService stocks) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.gov = gov;
        this.stocks = stocks;
        this.deposits = st.prefix + "deposits";
        this.loans = st.prefix + "loans";
        this.requests = st.prefix + "loan_requests";
        this.debts = new DebtService(settings, st, gov);
        companies.setDebts(debts);
        gov.addLiquidationHook(this::onLiquidate);
    }

    private static void requireBank(Company co) {
        if (!co.isCorporation() || !co.industry().bank()) {
            throw new CompanyException(co.display() + " は法人の金融業ではないので、預金・貸付を扱えません。");
        }
    }

    // ------------------------------------------------------------------ 預金

    public String setRate(UUID actor, String tag, BigDecimal weeklyPctIn, long now) throws SQLException {
        // DB は小数2桁で持つ。計算と表示もそろえる（3桁目以降を書くと、保存とずれていた）
        BigDecimal weeklyPct = weeklyPctIn.setScale(2, RoundingMode.DOWN);
        if (weeklyPct.signum() < 0 || weeklyPct.compareTo(settings.depositRateMax) > 0) {
            throw new CompanyException("預金の利率は 0〜" + settings.depositRateMax.stripTrailingZeros().toPlainString() + "%（週）です。");
        }
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            if (!x.officer()) {
                throw new CompanyException("社長・副社長だけが決められます。");
            }
            requireBank(x.co());
            st.exec(c, "UPDATE " + st.companies + " SET deposit_rate = ?, next_interest_at = COALESCE(next_interest_at, ?) WHERE id = ?",
                    weeklyPct, now + settings.interestIntervalMillis, x.co().id());
            st.news(c, x.co().id(), "RATE", x.co().display() + " の預金の利率が 週 " + weeklyPct.stripTrailingZeros().toPlainString() + "% になりました。", now);
            return "預金の利率を 週 " + weeklyPct.stripTrailingZeros().toPlainString() + "% にしました。";
        });
    }

    /** 預ける。お金は本人から引いてある。 */
    public BigDecimal deposit(UUID uuid, String tag, BigDecimal amount, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = st.company(c, stocks.byTag(c, tag).id(), true);
            requireBank(co);
            if (co.status() != CompanyStatus.ACTIVE || co.suspended(now)) {
                throw new CompanyException(co.display() + " はいま預金を受け付けていません。");
            }
            st.moveMoney(c, co, amount, now, uuid, LedgerKind.CUSTOMER_DEPOSIT, "預金");
            st.exec(c, "UPDATE " + st.companies + " SET deposits_total = deposits_total + ? WHERE id = ?", amount, co.id());
            st.exec(c, "INSERT INTO " + deposits + " (company_id, uuid, principal) VALUES (?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE principal = principal + VALUES(principal)", co.id(), uuid, amount);
            return st.one(c, "SELECT principal FROM " + deposits + " WHERE company_id = ? AND uuid = ?", rs -> rs.getBigDecimal(1), co.id(), uuid);
        });
    }

    /**
     * 払い戻す。足りなければ断る（取り付けとして運営に記録）。
     * 振り込めなかったときは会社へ戻さず、運営の記録に残す（会社へ戻すと、減らした預金の元本が戻らず預金者が損をする）。
     */
    public Payout withdraw(UUID uuid, String tag, BigDecimal amount, long now) throws SQLException {
        Object r = st.db.tx(c -> {
            Company co = st.company(c, stocks.byTag(c, tag).id(), true);
            BigDecimal principal = st.one(c, "SELECT principal FROM " + deposits + " WHERE company_id = ? AND uuid = ? FOR UPDATE",
                    rs -> rs.getBigDecimal(1), co.id(), uuid);
            if (principal == null || principal.compareTo(amount) < 0) {
                throw new CompanyException("預金が足りません（" + Money.format(principal == null ? BigDecimal.ZERO : principal) + "）。");
            }
            if (co.balance().compareTo(amount) < 0) {
                // ここで投げると記録ごと巻き戻るので、記録は別のトランザクションで残す
                return co;
            }
            st.moveMoney(c, co, amount.negate(), now, uuid, LedgerKind.CUSTOMER_WITHDRAW, "預金の払い戻し");
            st.exec(c, "UPDATE " + st.companies + " SET deposits_total = GREATEST(deposits_total - ?, 0) WHERE id = ?", amount, co.id());
            if (principal.compareTo(amount) == 0) {
                st.exec(c, "DELETE FROM " + deposits + " WHERE company_id = ? AND uuid = ?", co.id(), uuid);
            } else {
                st.exec(c, "UPDATE " + deposits + " SET principal = principal - ? WHERE company_id = ? AND uuid = ?", amount, co.id(), uuid);
            }
            return new Payout(co.id(), uuid, amount, false, "預金の払い戻し（" + co.display() + "）");
        });
        if (r instanceof Company co) {
            st.db.tx(c -> {
                st.adminLog(c, null, co.id(), uuid, "BANK_SHORT", "払い戻し " + amount.toPlainString() + " に対し残高 " + co.balance().toPlainString(), now);
                st.noticeOfficers(c, co.id(), co.display() + " は預金の払い戻し（" + Money.format(amount) + "）に応じられませんでした。", now);
                return null;
            });
            throw new CompanyException(co.display() + " はいま払い戻しに応じられません（銀行の残高不足）。運営に記録されました。");
        }
        return (Payout) r;
    }

    public List<String> myDeposits(UUID uuid) throws SQLException {
        return st.db.read(c -> {
            List<String> out = new ArrayList<>();
            out.add("あなたの預金");
            for (Object[] r : st.list(c, "SELECT d.principal, co.tag, co.name, co.deposit_rate FROM " + deposits + " d JOIN " + st.companies
                    + " co ON co.id = d.company_id WHERE d.uuid = ?", rs -> new Object[] {rs.getBigDecimal(1), rs.getString(2),
                    rs.getString(3), rs.getBigDecimal(4)}, uuid)) {
                out.add("§f[" + r[1] + "] " + r[2] + " §a" + Money.format((BigDecimal) r[0]) + " §7利率 週 "
                        + ((BigDecimal) r[3]).stripTrailingZeros().toPlainString() + "%");
            }
            if (out.size() == 1) {
                out.add("§7ありません。預ける: /company deposit <銀行のタグ> <金額>");
            }
            return out;
        });
    }

    public List<String> banks() throws SQLException {
        return st.db.read(c -> {
            List<String> out = new ArrayList<>();
            out.add("銀行（法人の金融業）");
            for (Company co : st.list(c, "SELECT * FROM " + st.companies + " WHERE ind_bank = 1 AND type = 'CORPORATION'"
                    + " AND status <> 'DISSOLVED' ORDER BY deposits_total DESC", st::company)) {
                BigDecimal cover = co.depositsTotal().signum() == 0 ? null
                        : co.balance().multiply(new BigDecimal(100)).divide(co.depositsTotal(), 0, RoundingMode.DOWN);
                out.add("§f" + co.display() + " §7利率 週 " + co.depositRate().stripTrailingZeros().toPlainString() + "% 預金総額 "
                        + Money.format(co.depositsTotal()) + (cover == null ? "" : " 支払い余力 " + cover + "%"));
            }
            if (out.size() == 1) {
                out.add("§7ありません。");
            }
            return out;
        });
    }

    /** 利息を元本に足す（定期処理）。 */
    public List<Payout> payInterest(long now) throws SQLException {
        List<Long> due = st.db.read(c -> st.list(c, "SELECT id FROM " + st.companies + " WHERE deposit_rate > 0 AND status <> 'DISSOLVED'"
                + " AND next_interest_at IS NOT NULL AND next_interest_at <= ?", rs -> rs.getLong(1), now));
        for (long id : due) {
            st.db.tx(c -> {
                Company co = st.company(c, id, true);
                Long next = st.one(c, "SELECT next_interest_at FROM " + st.companies + " WHERE id = ?", rs -> rs.getLong(1), id);
                if (co == null || next == null || next > now) {
                    return null;
                }
                st.exec(c, "UPDATE " + st.companies + " SET next_interest_at = ? WHERE id = ?", next + settings.interestIntervalMillis, id);
                BigDecimal rate = co.depositRate().divide(new BigDecimal(100), 8, RoundingMode.DOWN);
                List<Object[]> ds = st.list(c, "SELECT uuid, principal FROM " + deposits + " WHERE company_id = ? FOR UPDATE",
                        rs -> new Object[] {rs.getString(1), rs.getBigDecimal(2)}, id);
                BigDecimal total = BigDecimal.ZERO;
                for (Object[] d : ds) {
                    total = total.add(((BigDecimal) d[1]).multiply(rate).setScale(2, RoundingMode.DOWN));
                }
                if (total.signum() <= 0) {
                    return null;
                }
                // 利息は預金者への借りが増えること。会社が自由に使える額から出せなければ払わない
                if (co.free(settings.reserveRatio).compareTo(total) < 0) {
                    st.adminLog(c, null, id, null, "INTEREST_UNPAID", "利息 " + total.toPlainString() + " を払えず", now);
                    st.noticeOfficers(c, id, co.display() + " は預金の利息 " + Money.format(total) + " を払えませんでした。", now);
                    return null;
                }
                for (Object[] d : ds) {
                    BigDecimal i = ((BigDecimal) d[1]).multiply(rate).setScale(2, RoundingMode.DOWN);
                    if (i.signum() > 0) {
                        st.exec(c, "UPDATE " + deposits + " SET principal = principal + ? WHERE company_id = ? AND uuid = ?", i, id, d[0]);
                        st.notice(c, UUID.fromString((String) d[0]), id, co.display() + " の預金に利息 " + Money.format(i) + " が付きました。", now);
                    }
                }
                st.exec(c, "UPDATE " + st.companies + " SET deposits_total = deposits_total + ? WHERE id = ?", total, id);
                st.exec(c, "INSERT INTO " + st.ledger + " (company_id, at, actor_uuid, kind, amount, balance_after, memo) VALUES (?, ?, NULL, 'INTEREST', 0, ?, ?)",
                        id, now, co.balance(), "預金の利息 " + total.toPlainString() + " を元本に加算");
                return null;
            });
        }
        return List.of();
    }

    // ------------------------------------------------------------------ 貸付

    /** 1回あたりの利率で計算する元利均等。間隔は利率上限と期日の計算で扱う。 */
    public static BigDecimal installment(BigDecimal principal, BigDecimal ratePct, int periods) {
        if (periods <= 0) throw new CompanyException("返済回数は1以上です。");
        BigDecimal r = ratePct.movePointLeft(2);
        if (r.signum() == 0) return principal.divide(BigDecimal.valueOf(periods), 2, RoundingMode.UP);
        java.math.MathContext mc = java.math.MathContext.DECIMAL128;
        BigDecimal factor = BigDecimal.ONE.add(r).pow(periods, mc);
        return principal.multiply(r, mc).multiply(factor, mc).divide(factor.subtract(BigDecimal.ONE), 2, RoundingMode.UP);
    }

    public static BigDecimal interest(BigDecimal remaining, BigDecimal ratePct) {
        return remaining.multiply(ratePct).movePointLeft(2).setScale(2, RoundingMode.UP);
    }

    public void validateTerms(BigDecimal principal, BigDecimal rate, int days, Integer periods, RepayMode mode, BigDecimal collateral) {
        if (principal.signum() <= 0 || principal.precision() - principal.scale() > 18) throw new CompanyException("元本は0より大きく、18桁以内にしてください。");
        if (days < settings.loanIntervalDaysMin || days > settings.loanIntervalDaysMax)
            throw new CompanyException("間隔は " + settings.loanIntervalDaysMin + "〜" + settings.loanIntervalDaysMax + " 日です。");
        boolean over = mode == RepayMode.AMORTIZED
                ? rate.multiply(BigDecimal.valueOf(7)).compareTo(settings.loanRateMax.multiply(BigDecimal.valueOf(days))) > 0
                : rate.compareTo(settings.interestOnlyRateMaxPerDay.multiply(BigDecimal.valueOf(days))) > 0;
        if (rate.signum() < 0 || over) throw new CompanyException("貸付の利率が上限を超えています（元利均等は週 " + settings.loanRateMax.stripTrailingZeros().toPlainString()
                + "%、利息のみは1日 " + settings.interestOnlyRateMaxPerDay.stripTrailingZeros().toPlainString() + "%）。");
        if (mode == RepayMode.AMORTIZED && (periods == null || periods < 1 || periods > settings.loanMaxWeeks))
            throw new CompanyException("返済回数は 1〜" + settings.loanMaxWeeks + " 回です。");
        if (mode == RepayMode.INTEREST_ONLY && periods != null) throw new CompanyException("利息のみには返済回数を指定できません。");
        if (collateral.signum() < 0 || collateral.compareTo(principal) > 0) throw new CompanyException("担保は0以上・元本以下です。");
    }

    /** 旧内部呼び出しも週=7日として新しい契約にまとめる。 */
    public long offerLoan(UUID actor, String tag, String borrower, BigDecimal principal, BigDecimal rate, int periods, long now) throws SQLException {
        return offerLoan(actor, tag, borrower, principal, rate, 7, periods, RepayMode.AMORTIZED, null, BigDecimal.ZERO, now);
    }
    public long offerLoan(UUID actor, String tag, String borrowerSpec, BigDecimal principal, BigDecimal rate, int days,
                          Integer periods, RepayMode mode, String guarantorName, BigDecimal collateral, long now) throws SQLException {
        if (!mailbox.available()) throw new CompanyException("mailbox がないため貸付を申し込めません。");
        BigDecimal p = principal.setScale(2, RoundingMode.DOWN), r = rate.setScale(2, RoundingMode.DOWN), col = collateral.setScale(2, RoundingMode.DOWN);
        validateTerms(p, rate, days, periods, mode, col);
        long id = st.db.tx(c -> {
            Ctx x = lender(c, actor, tag);
            Holder b = stocks.parseHolder(c, borrowerSpec);
            return offer(c, actor, x.co(), b, p, r, days, periods, mode, guarantorName, col, null, now);
        });
        sendOffer(id, now);
        return id;
    }
    public long offerRequest(UUID actor, String tag, long requestId, BigDecimal rate, String guarantor, BigDecimal collateral, long now) throws SQLException {
        if (!mailbox.available()) throw new CompanyException("mailbox がないため貸付を申し込めません。");
        long id = st.db.tx(c -> {
            Ctx x = lender(c, actor, tag);
            Request req = request(c, requestId, true);
            if (req == null || req.bank() != x.co().id() || !"OPEN".equals(req.status()) || req.created() + settings.requestMillis <= now)
                throw new CompanyException("申し出られる借入依頼ではありません。");
            validateTerms(req.principal(), rate, req.days(), req.periods(), req.mode(), collateral);
            return offer(c, actor, x.co(), Holder.parse(req.borrower()), req.principal(), rate.setScale(2, RoundingMode.DOWN),
                    req.days(), req.periods(), req.mode(), guarantor, collateral.setScale(2, RoundingMode.DOWN), requestId, now);
        });
        sendOffer(id, now);
        return id;
    }
    private Ctx lender(Connection c, UUID actor, String tag) throws SQLException {
        Ctx x = companies.ctx(c, actor, tag, true);
        if (!x.officer()) throw new CompanyException("社長・副社長だけが貸付を申し込めます。");
        requireBank(x.co());
        return x;
    }
    private long offer(Connection c, UUID actor, Company bank, Holder b, BigDecimal principal, BigDecimal rate, int days,
                       Integer periods, RepayMode mode, String guarantorName, BigDecimal collateral, Long requestId, long now) throws SQLException {
        if (b.isCompany() && b.company() == bank.id()) throw new CompanyException("自社には貸せません。");
        UUID recipient = recipient(c, b);
        if (debts.blocked(c, recipient)) throw new CompanyException("借り手（会社の場合は社長）に借金の制限があるため申し出られません。");
        UUID guarantor = null;
        if (guarantorName != null) {
            var g = st.playerByName(c, guarantorName);
            if (g == null) throw new CompanyException("保証人が見つかりません。");
            guarantor = g.uuid();
            if (guarantor.equals(actor) || guarantor.equals(recipient)) throw new CompanyException("本人・借り手は保証人にできません。");
            if (debts.blocked(c, guarantor)) throw new CompanyException("保証人に借金の制限があります。");
        }
        LoanTerms terms = new LoanTerms(bank.id(), b.key(), principal, rate, days, periods, mode, guarantor, collateral);
        BigDecimal inst = mode == RepayMode.AMORTIZED ? installment(principal, rate, periods) : interest(principal, rate);
        BigDecimal remaining = mode == RepayMode.AMORTIZED ? inst.multiply(BigDecimal.valueOf(periods)) : principal;
        if (remaining.precision() - remaining.scale() > 18) throw new CompanyException("返済総額が保存できる範囲を超えます。");
        long id = st.insert(c, "INSERT INTO " + loans + " (lender, borrower, principal, rate, weeks, periods, mode, interval_days, guarantor,"
                + " collateral, installment, remaining, status, created_at, request_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OFFERED', ?, ?)",
                terms.lender(), terms.borrowerKey(), principal, rate, periods == null ? 0 : periods, periods, mode, days, guarantor, collateral, inst, remaining, now, requestId);
        st.exec(c, "UPDATE " + requests + " SET status = 'ANSWERED', loan_id = ? WHERE bank_id = ? AND borrower = ? AND status = 'OPEN' AND created_at > ?",
                id, bank.id(), b.key(), now - settings.requestMillis);
        if (requestId == null) {
            Long answered = st.one(c, "SELECT id FROM " + requests + " WHERE loan_id = ? ORDER BY id LIMIT 1", rs -> rs.getLong(1), id);
            st.exec(c, "UPDATE " + loans + " SET request_id = ? WHERE id = ?", answered, id);
        }
        stocks.notifyHolder(c, b, bank.id(), bank.display() + " から貸付契約 #" + id + "。mailbox の契約書を確認し /company confirm " + id + "（" + GovernanceService.hours(settings.offerMillis) + "以内）。", now);
        if (guarantor != null) st.notice(c, guarantor, bank.id(), "貸付契約 #" + id + " の保証人を依頼されました。契約書を確認し /company confirm " + id, now);
        if (b.isPlayer()) {
            int n = debts.linked(c, b.player()).size();
            if (n > 0) st.notice(c, actor, bank.id(), "相手には同じ回線のアカウントが " + n + " 件あります", now);
        }
        return id;
    }
    private UUID recipient(Connection c, Holder b) throws SQLException {
        if (b.isPlayer()) return b.player();
        UUID president = st.one(c, "SELECT uuid FROM " + st.members + " WHERE company_id = ? AND role = 'PRESIDENT'", rs -> UUID.fromString(rs.getString(1)), b.company());
        if (president == null) throw new CompanyException("借り手の会社に社長がいません。");
        return president;
    }
    private ContractBook.LoanView view(Connection c, long id) throws SQLException {
        return st.one(c, "SELECT * FROM " + loans + " WHERE id = ?", rs -> new ContractBook.LoanView(id,
                st.company(c, rs.getLong("lender"), false).display(), stocks.holderName(c, Holder.parse(rs.getString("borrower"))),
                rs.getString("guarantor") == null ? null : stocks.holderName(c, Holder.player(UUID.fromString(rs.getString("guarantor")))),
                rs.getBigDecimal("principal"), rs.getBigDecimal("rate"), rs.getInt("interval_days"), (Integer) rs.getObject("periods"),
                RepayMode.valueOf(rs.getString("mode")), rs.getBigDecimal("installment"), rs.getBigDecimal("collateral"), rs.getLong("created_at") + settings.offerMillis), id);
    }
    private void sendBook(Connection c, long id, UUID to) throws SQLException {
        var p = st.player(c, to, false);
        ContractBook.LoanView v = view(c, id);
        mailbox.send(to, p == null ? to.toString() : p.name(), v.lender(), id, ContractBook.build(v, settings), settings.contractMailDays);
    }
    private void sendOffer(long id, long now) throws SQLException {
        try {
            st.db.read(c -> {
                Object[] l = loan(c, id);
                sendBook(c, id, recipient(c, Holder.parse((String) l[1])));
                if (l[16] != null) sendBook(c, id, UUID.fromString((String) l[16]));
                return null;
            });
            st.db.tx(c -> st.exec(c, "UPDATE " + loans + " SET contract_ready = 1 WHERE id = ? AND status = 'OFFERED'", id));
        } catch (RuntimeException | SQLException e) {
            st.db.tx(c -> {
                st.exec(c, "UPDATE " + loans + " SET status = 'CANCELLED' WHERE id = ? AND status = 'OFFERED'", id);
                st.exec(c, "UPDATE " + requests + " SET status = 'OPEN', loan_id = NULL WHERE loan_id = ? AND status = 'ANSWERED'", id);
                st.adminLog(c, null, null, null, "CONTRACT_MAIL_FAILED", "契約 #" + id + " の送信失敗・取消", now);
                return null;
            });
            throw e;
        }
    }
    public record Confirmation(boolean active, List<Payout> payouts, String message, boolean fundingShort) {
        public Confirmation(boolean active, List<Payout> payouts, String message) { this(active, payouts, message, false); }
    }
    public static final String CONSENT = "契約書を読んだかどうかにかかわらず、confirm をもって全条項に同意したものとみなします";
    private boolean borrowerActor(Connection c, UUID actor, Holder b) throws SQLException {
        if (b.isPlayer()) return b.player().equals(actor);
        Company co = st.company(c, b.company(), false);
        return co != null && GovernanceService.isOfficer(co, st.member(c, co.id(), actor));
    }
    private Object[] confirmable(Connection c, UUID actor, long id, long now) throws SQLException {
        Object[] l = loan(c, id);
        Boolean ready = st.one(c, "SELECT contract_ready FROM " + loans + " WHERE id = ?", rs -> rs.getBoolean(1), id);
        if (l == null || !Boolean.TRUE.equals(ready) || !"OFFERED".equals(l[7]) || (Long) l[8] + settings.offerMillis <= now)
            throw new CompanyException("同意できる貸付契約ではありません（#" + id + "）。");
        if (!borrowerActor(c, actor, Holder.parse((String) l[1])) && !actor.toString().equals(l[16])) throw new CompanyException("借り手・借り手の会社の社長と副社長・保証人だけが同意できます。");
        if (debts.blocked(c, recipient(c, Holder.parse((String) l[1]))) || (l[16] != null && debts.blocked(c, UUID.fromString((String) l[16]))))
            throw new CompanyException("借り手または保証人に借金の制限があるため成立できません。預かり担保は失効時に返ります。");
        return l;
    }
    public BigDecimal collateralDue(UUID actor, long id, long now) throws SQLException {
        return st.db.read(c -> {
            Object[] l = confirmable(c, actor, id, now);
            Holder b = Holder.parse((String) l[1]);
            return b.isPlayer() && b.player().equals(actor) && !(Boolean) l[17] ? (BigDecimal) l[19] : BigDecimal.ZERO;
        });
    }
    public Confirmation confirmLoan(UUID actor, long id, BigDecimal prepaid, long now) throws SQLException {
        Confirmation result = st.db.tx(c -> {
            Object[] l = confirmable(c, actor, id, now);
            Holder b = Holder.parse((String) l[1]);
            List<Payout> payouts = new ArrayList<>();
            BigDecimal used = BigDecimal.ZERO;
            if (borrowerActor(c, actor, b) && !(Boolean) l[17]) {
                BigDecimal col = (BigDecimal) l[19];
                if (b.isCompany()) gov.debitFree(c, b.company(), col, now, actor, LedgerKind.LOAN_REPAY_OUT, "担保の預け入れ #" + id);
                else {
                    if (prepaid.compareTo(col) < 0) throw new CompanyException("担保の所持金が足りません。");
                    used = col;
                }
                st.exec(c, "UPDATE " + loans + " SET collateral_held = ?, borrower_ok = 1 WHERE id = ?", col, id);
            }
            if (actor.toString().equals(l[16])) st.exec(c, "UPDATE " + loans + " SET guarantor_ok = 1 WHERE id = ?", id);
            if (prepaid.compareTo(used) > 0) payouts.add(new Payout((Long) l[0], actor, prepaid.subtract(used), false, "重複した担保の返却 #" + id));
            l = loan(c, id);
            if (!(Boolean) l[17] || (l[16] != null && !(Boolean) l[18])) return new Confirmation(false, payouts, "同意を記録しました。もう一方の同意を待っています。");
            Company bank = st.company(c, (Long) l[0], true);
            if (bank == null || bank.dissolved() || bank.free(settings.reserveRatio).compareTo((BigDecimal) l[2]) < 0)
                return new Confirmation(false, payouts, "同意と担保を記録しましたが、銀行の自由資金が足りず成立しません。期限内に再度 confirm できます。担保は失効時に返ります。", true);
            gov.debitFree(c, bank.id(), (BigDecimal) l[2], now, actor, LedgerKind.LOAN_OUT, "貸付 #" + id);
            st.exec(c, "UPDATE " + loans + " SET status = 'ACTIVE', next_due_at = ? WHERE id = ?", now + (Integer) l[15] * Settings.DAY, id);
            if (b.isCompany()) gov.credit(c, b.company(), (BigDecimal) l[2], now, actor, LedgerKind.LOAN_IN, "借入 #" + id);
            else payouts.add(new Payout(bank.id(), b.player(), (BigDecimal) l[2], false, "借入 #" + id));
            stocks.notifyHolder(c, b, bank.id(), "貸付契約 #" + id + " が成立しました。", now);
            st.noticeOfficers(c, bank.id(), "貸付契約 #" + id + " が成立しました。", now);
            if (l[16] != null) st.notice(c, UUID.fromString((String) l[16]), bank.id(), "保証した貸付契約 #" + id + " が成立しました。", now);
            // 貸付元本を含め、成立と同じコミットで Payout の受け取り待ちへ置く。
            enqueue(c, payouts, now);
            return new Confirmation(true, List.of(), "貸付契約 #" + id + " が成立しました。間隔ごとに自動で返済します。");
        });
        if (result.active()) {
            try {
                st.db.read(c -> { Object[] l = loan(c, id); sendBook(c, id, recipient(c, Holder.company((Long) l[0]))); return null; });
            } catch (RuntimeException | SQLException e) {
                try {
                    st.db.tx(c -> { st.adminLog(c, null, null, null, "CONTRACT_COPY_FAILED", "契約 #" + id + " の銀行控え送信失敗", now); return null; });
                } catch (SQLException logFailure) {
                    // 成立はコミット済み。呼び元に失敗を返すと、預かり担保が誤って返金される。
                    java.util.logging.Logger.getLogger("DomCompany").warning("契約 #" + id + " の銀行控え送信と失敗記録に失敗しました。");
                }
            }
        }
        return result;
    }
    /** SelfTest / 旧内部呼び出し用。実際のコマンドは confirmLoan を使う。 */
    public Payout acceptLoan(UUID actor, boolean asCompany, long loanId, long now) throws SQLException {
        confirmLoan(actor, loanId, BigDecimal.ZERO, now);
        // 元本は confirmLoan 内で待ち行列に記録済み。
        return null;
    }
    private void enqueue(Connection c, List<Payout> payouts, long now) throws SQLException {
        for (Payout p : payouts) st.exec(c, "INSERT INTO " + st.prefix + "payouts (uuid, amount, memo, company_id, refund, created_at) VALUES (?, ?, ?, ?, 0, ?)",
                p.to(), p.amount(), p.memo(), p.companyId(), now);
    }

    /** 取り立ての結果がこの時間返ってこなければ、台が落ちたとみなす。 */
    private static final long COLLECT_TIMEOUT = 10 * 60 * 1000L;

    /** [lender, borrower, principal, rate, weeks, installment, remaining, status, created_at, next_due_at, missed, paid_count,
     *  collecting_amount, collecting_at, mode, interval_days, guarantor, borrower_ok, guarantor_ok,
     *  collateral, collateral_held, debt_remaining, recovery_stage] */
    private Object[] loan(Connection c, long id) throws SQLException {
        return st.one(c, "SELECT lender, borrower, principal, rate, weeks, installment, remaining, status, created_at, next_due_at, missed, paid_count,"
                + " collecting_amount, collecting_at, mode, interval_days, guarantor, borrower_ok, guarantor_ok, collateral, collateral_held, debt_remaining, recovery_stage FROM " + loans + " WHERE id = ? FOR UPDATE", rs -> new Object[] {rs.getLong(1), rs.getString(2),
                rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getInt(5), rs.getBigDecimal(6), rs.getBigDecimal(7), rs.getString(8), rs.getLong(9),
                rs.getLong(10), rs.getInt(11), rs.getInt(12), rs.getBigDecimal(13), (Long) rs.getObject(14), RepayMode.valueOf(rs.getString(15)), rs.getInt(16), rs.getString(17),
                rs.getBoolean(18), rs.getBoolean(19), rs.getBigDecimal(20), rs.getBigDecimal(21), rs.getBigDecimal(22), rs.getInt(23)}, id);
    }

    /**
     * 返済日が来た貸付を処理する。借り手が会社ならこの中で口座から引き、プレイヤーなら取り立てを返す
     * （返済日は先に進めておくので、3台が同時に来ても1回だけ）。
     */
    public List<Collection> collectDue(long now) throws SQLException {
        List<Collection> out = new ArrayList<>();
        // 取り立ての結果が返ってこないまま時間が過ぎたもの（台が落ちた）。引けたかどうか分からないので、
        // 落としたことにはせず運営の記録に残して印を外す
        st.db.tx(c -> {
            for (Long id : st.list(c, "SELECT id FROM " + loans + " WHERE recovery_stage = 0 AND collecting_at IS NOT NULL AND collecting_at < ? FOR UPDATE",
                    rs -> rs.getLong(1), (now - COLLECT_TIMEOUT) * 1000)) {
                st.adminLog(c, null, null, null, "COLLECTION_UNKNOWN", "貸付 #" + id + " の取り立ての結果が返ってこなかった", now);
                st.exec(c, "UPDATE " + loans + " SET collecting_amount = NULL, collecting_at = NULL WHERE id = ?", id);
            }
            return null;
        });
        List<Long> due = st.db.read(c -> st.list(c, "SELECT id FROM " + loans + " WHERE status IN ('ACTIVE', 'LATE') AND next_due_at <= ?"
                + " AND collecting_at IS NULL", rs -> rs.getLong(1), now));
        for (long id : due) {
            Collection col = st.db.tx(c -> {
                Object[] l = loan(c, id);
                if (l == null || !("ACTIVE".equals(l[7]) || "LATE".equals(l[7])) || (Long) l[9] > now || l[12] != null) {
                    return null;
                }
                Holder b = Holder.parse((String) l[1]);
                if (b.isPlayer() && st.onlineElsewhere(c, b.player(), settings.serverName)) {
                    return null; // 借り手がいる台が取り立てる
                }
                st.exec(c, "UPDATE " + loans + " SET next_due_at = next_due_at + ? WHERE id = ?", (Integer) l[15] * Settings.DAY, id);
                BigDecimal amount = l[14] == RepayMode.INTEREST_ONLY ? interest((BigDecimal) l[6], (BigDecimal) l[3]) : ((BigDecimal) l[5]).min((BigDecimal) l[6]);
                if (amount.signum() <= 0) {
                    paid(c, id, (Long) l[0], BigDecimal.ZERO, now);
                    return null;
                }
                if (b.isPlayer()) {
                    // 結果が返るまで、ほかの台もこの台も次を作らない（何回分も遅れているとき、
                    // 同じ残額から取り立てを2本作って取りすぎていた）
                    // 印は取り立てごとに違う値（時刻のミリ秒 × 1000 ＋ 貸付番号の下3桁）
                    long mark = now * 1000 + (id % 1000);
                    st.exec(c, "UPDATE " + loans + " SET collecting_amount = ?, collecting_at = ? WHERE id = ?", amount, mark, id);
                    return new Collection(id, (Long) l[0], b.player(), amount, mark);
                }
                Company bc = st.company(c, b.company(), true);
                if (bc != null && !bc.dissolved() && bc.free(settings.reserveRatio).compareTo(amount) >= 0) {
                    st.moveMoney(c, bc, amount.negate(), now, null, LedgerKind.LOAN_REPAY_OUT, "返済 #" + id);
                    paid(c, id, (Long) l[0], amount, now);
                } else {
                    missed(c, id, now);
                }
                return null;
            });
            if (col != null) {
                out.add(col);
            }
        }
        return out;
    }

    /**
     * プレイヤーからの取り立ての結果を記録する。引いたのに受け取れない分（その間に繰り上げで完済した・
     * 貸し手が解散した）は借り手へ返す。返り値はその返金（なければ null）。
     */
    public Payout applyCollection(Collection col, boolean ok, long now) throws SQLException {
        return st.db.tx(c -> {
            Object[] l = loan(c, col.loanId());
            // 印で照合する（額だけだと、時間切れの古い取り立ての結果を新しい取り立てと取り違える）
            boolean mine = l != null && l[13] != null && (Long) l[13] == col.mark() && (Integer) l[22] == 0;
            if (mine) {
                st.exec(c, "UPDATE " + loans + " SET collecting_amount = NULL, collecting_at = NULL WHERE id = ?", col.loanId());
            }
            if (!ok) {
                if (mine && ("ACTIVE".equals(l[7]) || "LATE".equals(l[7]))) {
                    missed(c, col.loanId(), now);
                }
                return null;
            }
            BigDecimal take = BigDecimal.ZERO;
            Company lc = l == null ? null : st.company(c, (Long) l[0], false);
            if (mine && ("ACTIVE".equals(l[7]) || "LATE".equals(l[7])) && lc != null && !lc.dissolved()) {
                take = l[14] == RepayMode.INTEREST_ONLY ? col.amount() : col.amount().min((BigDecimal) l[6]);
                if (take.signum() > 0) {
                    paid(c, col.loanId(), col.lender(), take, now);
                }
            }
            BigDecimal back = col.amount().subtract(take);
            return back.signum() > 0 ? new Payout(col.lender(), col.borrower(), back, false, "取り立ての返金 #" + col.loanId()) : null;
        });
    }

    private void paid(Connection c, long id, long lender, BigDecimal amount, long now) throws SQLException {
        Company lc = st.company(c, lender, true);
        if (lc != null && !lc.dissolved()) {
            st.moveMoney(c, lc, amount, now, null, LedgerKind.LOAN_REPAY_IN, "返済の受け取り #" + id);
        }
        Object[] l = loan(c, id);
        if (l[14] == RepayMode.INTEREST_ONLY) {
            st.exec(c, "UPDATE " + loans + " SET paid_count = paid_count + 1, missed = 0, status = 'ACTIVE' WHERE id = ?", id);
        } else {
            st.exec(c, "UPDATE " + loans + " SET remaining = GREATEST(remaining - ?, 0), paid_count = paid_count + 1, missed = 0,"
                    + " status = IF(remaining <= 0, 'DONE', 'ACTIVE') WHERE id = ?", amount, id);
            List<Payout> out = new ArrayList<>();
            if (loan(c, id)[7].equals("DONE")) refundCollateral(c, id, now, out);
            enqueue(c, out, now);
        }
    }

    private void missed(Connection c, long id, long now) throws SQLException {
        Object[] before = loan(c, id);
        if (before[14] == RepayMode.INTEREST_ONLY) st.exec(c, "UPDATE " + loans + " SET remaining = remaining + ? WHERE id = ?",
                interest((BigDecimal) before[6], (BigDecimal) before[3]), id);
        st.exec(c, "UPDATE " + loans + " SET missed = missed + 1, total_missed = total_missed + 1,"
                + " status = IF(missed >= ?, 'DEFAULT', 'LATE') WHERE id = ?", settings.loanDefaultAfter, id);
        Object[] l = loan(c, id);
        Holder b = Holder.parse((String) l[1]);
        boolean def = "DEFAULT".equals(l[7]);
        stocks.notifyHolder(c, b, (Long) l[0], "貸付 #" + id + " の返済を引き落とせませんでした。" + (def ? "貸し倒れとして残債を回収します。" : "信用記録に残ります。"), now);
        st.noticeOfficers(c, (Long) l[0], "貸付 #" + id + " の返済が落ちました" + (def ? "（貸し倒れ）" : "") + "。", now);
        if (def) {
            st.exec(c, "UPDATE " + loans + " SET debt_remaining = remaining WHERE id = ?", id);
            st.adminLog(c, null, (Long) l[0], b.isPlayer() ? b.player() : null, "LOAN_DEFAULT", "#" + id + " " + b.key(), now);
            enqueue(c, debts.collect(c, id, now), now);
        }
    }

    /** 繰り上げ返済。プレイヤーは払い済み（amount）。会社は口座から。返り値は余りの返金。 */
    public Payout repay(UUID actor, boolean asCompany, long loanId, BigDecimal amount, long now) throws SQLException {
        return st.db.tx(c -> {
            Object[] l = loan(c, loanId);
            Holder me = stocks.actorHolder(c, actor, asCompany);
            if (l == null || !me.key().equals(l[1]) || !("ACTIVE".equals(l[7]) || "LATE".equals(l[7]) || "DEFAULT".equals(l[7]))) {
                throw new CompanyException("返済できる貸付ではありません（#" + loanId + "）。");
            }
            if (l[12] != null) {
                throw new CompanyException("いま自動の返済を処理中です。少し待ってからもう一度どうぞ。");
            }
            BigDecimal remaining = "DEFAULT".equals(l[7]) ? (BigDecimal) l[21] : (BigDecimal) l[6];
            if (amount.signum() <= 0) throw new CompanyException("返済額は0より大きくしてください。");
            if (l[14] == RepayMode.INTEREST_ONLY && amount.compareTo(remaining) < 0) throw new CompanyException("利息のみの元本は全額を一括返済してください。");
            BigDecimal pay = amount.min(remaining);
            if (me.isCompany()) {
                gov.debitFree(c, me.company(), pay, now, actor, LedgerKind.LOAN_REPAY_OUT, "繰り上げ返済 #" + loanId);
            }
            Company lc = st.company(c, (Long) l[0], true);
            if (lc != null && !lc.dissolved()) {
                st.moveMoney(c, lc, pay, now, actor, LedgerKind.LOAN_REPAY_IN, "繰り上げ返済の受け取り #" + loanId);
            }
            if ("DEFAULT".equals(l[7])) st.exec(c, "UPDATE " + loans + " SET remaining = GREATEST(remaining - ?, 0), debt_remaining = GREATEST(debt_remaining - ?, 0) WHERE id = ?", pay, pay, loanId);
            else st.exec(c, "UPDATE " + loans + " SET remaining = remaining - ?, missed = 0, status = IF(remaining <= 0, 'DONE', 'ACTIVE') WHERE id = ?", pay, loanId);
            if (remaining.compareTo(pay) <= 0) {
                List<Payout> refunds = new ArrayList<>();
                refundCollateral(c, loanId, now, refunds);
                enqueue(c, refunds, now);
            }
            BigDecimal over = amount.subtract(pay);
            return me.isPlayer() && over.signum() > 0 ? new Payout((Long) l[0], me.player(), over, false, "繰り上げ返済の余り") : null;
        });
    }

    public BigDecimal remaining(long loanId) throws SQLException {
        BigDecimal r = st.db.read(c -> st.one(c, "SELECT IF(status = 'DEFAULT', debt_remaining, remaining) FROM " + loans + " WHERE id = ?", rs -> rs.getBigDecimal(1), loanId));
        if (r == null) {
            throw new CompanyException("貸付 #" + loanId + " はありません。");
        }
        return r;
    }

    private record Request(long id, long bank, String borrower, BigDecimal principal, RepayMode mode, int days,
                           Integer periods, String status, long created) { }
    private Request request(Connection c, long id, boolean lock) throws SQLException {
        return st.one(c, "SELECT * FROM " + requests + " WHERE id = ?" + (lock ? " FOR UPDATE" : ""), rs -> new Request(
                id, rs.getLong("bank_id"), rs.getString("borrower"), rs.getBigDecimal("principal"), RepayMode.valueOf(rs.getString("mode")),
                rs.getInt("interval_days"), (Integer) rs.getObject("periods"), rs.getString("status"), rs.getLong("created_at")), id);
    }
    public long requestLoan(UUID actor, boolean asCompany, String tag, BigDecimal principal, RepayMode mode, int days, Integer periods, long now) throws SQLException {
        BigDecimal p = principal.setScale(2, RoundingMode.DOWN);
        validateTerms(p, BigDecimal.ZERO, days, periods, mode, BigDecimal.ZERO);
        return st.db.tx(c -> {
            // 同じ借り手から複数台で出す依頼の上限も直列化する。
            st.player(c, actor, true);
            Holder b = stocks.actorHolder(c, actor, asCompany);
            if (b.isCompany()) st.company(c, b.company(), true);
            if (debts.blocked(c, actor) || debts.blocked(c, recipient(c, b))) throw new CompanyException("借金の制限があるため借入を依頼できません。");
            Company bank = st.company(c, stocks.byTag(c, tag).id(), true);
            requireBank(bank);
            if (b.isCompany() && b.company() == bank.id()) throw new CompanyException("自社には借入を依頼できません。");
            st.exec(c, "UPDATE " + requests + " SET status = 'EXPIRED' WHERE borrower = ? AND status = 'OPEN' AND created_at <= ?", b.key(), now - settings.requestMillis);
            int count = st.one(c, "SELECT COUNT(*) FROM " + requests + " WHERE borrower = ? AND status = 'OPEN'", rs -> rs.getInt(1), b.key());
            if (count >= settings.requestMaxOpen) throw new CompanyException("借入依頼は同時に " + settings.requestMaxOpen + " 件までです。");
            int same = st.one(c, "SELECT COUNT(*) FROM " + requests + " WHERE bank_id = ? AND borrower = ? AND status = 'OPEN'", rs -> rs.getInt(1), bank.id(), b.key());
            if (same > 0) throw new CompanyException("同じ銀行への OPEN の借入依頼は1件までです。");
            long id = st.insert(c, "INSERT INTO " + requests + " (bank_id, borrower, principal, mode, interval_days, periods, status, created_at) VALUES (?, ?, ?, ?, ?, ?, 'OPEN', ?)",
                    bank.id(), b.key(), p, mode, days, periods, now);
            st.noticeOfficers(c, bank.id(), stocks.holderName(c, b) + " から借入依頼 #" + id + "（" + Money.format(p) + "）。/company loan requests", now);
            return id;
        });
    }
    public String resolveRequest(UUID actor, long id, boolean reject, long now) throws SQLException {
        return st.db.tx(c -> {
            Request r = request(c, id, true);
            if (r == null || !"OPEN".equals(r.status()) || r.created() + settings.requestMillis <= now) throw new CompanyException("有効な借入依頼ではありません。");
            if (reject) {
                Company bank = st.company(c, r.bank(), true);
                if (!GovernanceService.isOfficer(bank, st.member(c, bank.id(), actor))) throw new CompanyException("その銀行の社長・副社長だけが断れます。");
            } else if (!borrowerActor(c, actor, Holder.parse(r.borrower()))) throw new CompanyException("依頼者だけが取り下げられます。");
            st.exec(c, "UPDATE " + requests + " SET status = ? WHERE id = ?", reject ? "REJECTED" : "CANCELLED", id);
            stocks.notifyHolder(c, Holder.parse(r.borrower()), r.bank(), "借入依頼 #" + id + (reject ? " は銀行に断られました。" : " を取り下げました。"), now);
            return "借入依頼 #" + id + (reject ? " を断りました。" : " を取り下げました。");
        });
    }
    private String history(Connection c, String borrower) throws SQLException {
        return st.one(c, "SELECT COUNT(*), COALESCE(SUM(status = 'DONE'),0), COALESCE(SUM(total_missed),0), COALESCE(SUM(status = 'DEFAULT'),0), COALESCE(SUM(debt_remaining),0) FROM "
                + loans + " WHERE borrower = ? AND status IN ('ACTIVE','LATE','DEFAULT','DONE')", rs -> "借入 " + rs.getInt(1) + " 完済 " + rs.getInt(2)
                + " 延滞 " + rs.getInt(3) + " 貸し倒れ " + rs.getInt(4) + " 残債 " + Money.format(rs.getBigDecimal(5)), borrower);
    }
    public List<String> requests(UUID actor, String tag, long now) throws SQLException {
        return st.db.read(c -> {
            Ctx x = lender(c, actor, tag);
            List<String> out = new ArrayList<>(); out.add(x.co().display() + " への借入依頼");
            for (long id : st.list(c, "SELECT id FROM " + requests + " WHERE bank_id = ? AND status = 'OPEN' AND created_at > ? ORDER BY id", rs -> rs.getLong(1), x.co().id(), now - settings.requestMillis)) {
                Request r = request(c, id, false); Holder b = Holder.parse(r.borrower());
                int n = b.isPlayer() ? debts.linked(c, b.player()).size() : 0;
                out.add("§e依頼 #" + id + " " + stocks.holderName(c, b) + " " + Money.format(r.principal()) + " " + r.mode().label() + " " + r.days() + "日ごと "
                        + (r.periods() == null ? "期限なし" : r.periods() + "回") + " §7" + history(c, r.borrower())
                        + (n == 0 ? "" : " §c同じ回線のアカウントが " + n + " 件あります"));
            }
            if (out.size() == 1) out.add("§7ありません。");
            return out;
        });
    }

    public List<String> loans(UUID actor, boolean asCompany) throws SQLException {
        return st.db.read(c -> {
            Holder me = stocks.actorHolder(c, actor, asCompany);
            List<String> out = new ArrayList<>(); out.add("貸付契約・借入依頼");
            for (Object[] r : st.list(c, "SELECT id, lender, borrower, mode, interval_days, remaining, debt_remaining, status, next_due_at, rate FROM " + loans
                    + " WHERE (borrower = ? OR guarantor = ?" + (asCompany ? " OR lender = ?" : "") + ") AND status IN ('OFFERED','ACTIVE','LATE','DEFAULT') ORDER BY id DESC",
                    rs -> new Object[] {rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getInt(5), rs.getBigDecimal(6), rs.getBigDecimal(7), rs.getString(8), (Long) rs.getObject(9), rs.getBigDecimal(10)},
                    asCompany ? new Object[] {me.key(), actor, me.company()} : new Object[] {me.key(), actor})) {
                Company bank = st.company(c, (Long) r[1], false);
                out.add("§e#" + r[0] + " " + bank.display() + " → " + stocks.holderName(c, Holder.parse((String) r[2])) + " " + RepayMode.valueOf((String) r[3]).label()
                        + " " + r[4] + "日ごと 利率 " + ((BigDecimal) r[9]).stripTrailingZeros().toPlainString() + "% 残り " + Money.format((BigDecimal) r[5]) + " 借金 " + Money.format((BigDecimal) r[6]) + " " + status((String) r[7])
                        + " 次 " + (r[8] == null ? "未定" : Views.time((Long) r[8], settings.zone)));
            }
            for (Object[] r : st.list(c, "SELECT id, bank_id, principal, mode, interval_days, status FROM " + requests + " WHERE borrower = ? ORDER BY id DESC LIMIT 30",
                    rs -> new Object[] {rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3), rs.getString(4), rs.getInt(5), rs.getString(6)}, me.key())) {
                out.add("§b依頼 #" + r[0] + " → " + st.company(c, (Long) r[1], false).display() + " " + Money.format((BigDecimal) r[2]) + " "
                        + RepayMode.valueOf((String) r[3]).label() + " " + r[4] + "日ごと " + r[5]);
            }
            if (out.size() == 1) out.add("§7ありません。");
            return out;
        });
    }

    private static String status(String s) {
        return switch (s) {
            case "OFFERED" -> "§e申し込み中";
            case "ACTIVE" -> "§a返済中";
            case "LATE" -> "§c延滞";
            case "DEFAULT" -> "§4貸し倒れ";
            case "DONE" -> "§7完済";
            default -> "§7" + s;
        };
    }

    /** 信用記録。 */
    public List<String> credit(String spec) throws SQLException {
        return st.db.read(c -> {
            Holder h = stocks.parseHolder(c, spec);
            Object[] r = st.one(c, "SELECT COUNT(*), SUM(status = 'DONE'), SUM(status IN ('ACTIVE', 'LATE')), SUM(status = 'DEFAULT'),"
                    + " COALESCE(SUM(paid_count), 0), COALESCE(SUM(total_missed), 0), COALESCE(SUM(IF(status = 'DEFAULT', debt_remaining, IF(status IN ('ACTIVE','LATE'), remaining, 0))), 0)"
                    + " FROM " + loans + " WHERE borrower = ? AND status IN ('ACTIVE','LATE','DEFAULT','DONE')",
                    rs -> new Object[] {rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getBigDecimal(7)},
                    h.key());
            List<String> out = new ArrayList<>();
            out.add(stocks.holderName(c, h) + " の信用記録");
            out.add("§7借りた回数 §f" + r[0] + " §7完済 §f" + r[1] + " §7返済中 §f" + r[2] + " §7貸し倒れ §f" + r[3]);
            out.add("§7期日どおりの返済 §f" + r[4] + " 回 §7落とした返済 §f" + r[5] + " 回 §7いまの借金 §f" + Money.format((BigDecimal) r[6]));
            if (h.isPlayer()) out.add("§7保証人の責任を含む残債 §f" + Money.format(debts.outstanding(c, h.player())));
            return out;
        });
    }

    private void refundCollateral(Connection c, long id, long now, List<Payout> out) throws SQLException {
        Object[] l = loan(c, id); BigDecimal held = (BigDecimal) l[20];
        if (held.signum() <= 0) return;
        Holder b = Holder.parse((String) l[1]);
        if (b.isPlayer()) out.add(new Payout((Long) l[0], b.player(), held, false, "担保の返却 #" + id));
        else gov.credit(c, b.company(), held, now, null, LedgerKind.REFUND, "担保の返却 #" + id);
        st.exec(c, "UPDATE " + loans + " SET collateral_held = 0 WHERE id = ?", id);
    }
    public List<Payout> expireOffers(long now) throws SQLException {
        return st.db.tx(c -> {
            List<Payout> out = new ArrayList<>();
            for (long id : st.list(c, "SELECT id FROM " + loans + " WHERE status = 'OFFERED' AND created_at <= ? FOR UPDATE", rs -> rs.getLong(1), now - settings.offerMillis)) {
                refundCollateral(c, id, now, out);
                st.exec(c, "UPDATE " + loans + " SET status = 'EXPIRED' WHERE id = ?", id);
            }
            st.exec(c, "UPDATE " + requests + " SET status = 'EXPIRED' WHERE status = 'OPEN' AND created_at <= ?", now - settings.requestMillis);
            enqueue(c, out, now);
            return List.of();
        });
    }

    /** 清算: 預金者に先に返す。貸付は打ち切り（貸し手の解散）か貸し倒れ（借り手の解散）。 */
    private void onLiquidate(Connection c, Company co, long now, List<Payout> payouts) throws SQLException {
        Company fresh = st.company(c, co.id(), true);
        BigDecimal left = fresh.balance();
        for (Object[] d : st.list(c, "SELECT uuid, principal FROM " + deposits + " WHERE company_id = ? ORDER BY principal ASC FOR UPDATE",
                rs -> new Object[] {rs.getString(1), rs.getBigDecimal(2)}, co.id())) {
            BigDecimal pay = ((BigDecimal) d[1]).min(left);
            if (pay.signum() > 0) {
                fresh = st.company(c, co.id(), true);
                st.moveMoney(c, fresh, pay.negate(), now, null, LedgerKind.CUSTOMER_WITHDRAW, "清算による預金の返済");
                payouts.add(new Payout(co.id(), UUID.fromString((String) d[0]), pay, false, "預金の返済（" + co.display() + " の清算）"));
                left = left.subtract(pay);
            }
            if (pay.compareTo((BigDecimal) d[1]) < 0) {
                st.adminLog(c, null, co.id(), UUID.fromString((String) d[0]), "DEPOSIT_LOSS",
                        "清算で預金 " + ((BigDecimal) d[1]).toPlainString() + " のうち " + pay.toPlainString() + " しか返せず", now);
            }
        }
        st.exec(c, "DELETE FROM " + deposits + " WHERE company_id = ?", co.id());
        st.exec(c, "UPDATE " + st.companies + " SET deposits_total = 0, deposit_rate = 0 WHERE id = ?", co.id());
        for (long id : st.list(c, "SELECT id FROM " + loans + " WHERE (lender = ? AND status IN ('OFFERED','ACTIVE','LATE')) OR (borrower = ? AND status = 'OFFERED') FOR UPDATE",
                rs -> rs.getLong(1), co.id(), co.asHolder().key())) {
            refundCollateral(c, id, now, payouts);
            st.exec(c, "UPDATE " + loans + " SET status = 'CANCELLED' WHERE id = ?", id);
        }
        st.exec(c, "UPDATE " + loans + " SET status = 'DEFAULT', debt_remaining = remaining WHERE borrower = ? AND status IN ('ACTIVE', 'LATE')", co.asHolder().key());
        for (long id : st.list(c, "SELECT id FROM " + loans + " WHERE borrower = ? AND status = 'DEFAULT'", rs -> rs.getLong(1), co.asHolder().key())) payouts.addAll(debts.collect(c, id, now));
        st.exec(c, "UPDATE " + requests + " SET status = 'CANCELLED' WHERE status = 'OPEN' AND (bank_id = ? OR borrower = ?)", co.id(), co.asHolder().key());
    }
}
