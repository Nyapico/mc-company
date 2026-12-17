package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.command.Views;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyStatus;
import net.domcraft.domcompany.model.Holder;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.service.CompanyService.Ctx;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 株（法人だけ）。株主名簿・相対取引（譲渡制限）・配当・新株発行・株式分割・自己株式・清算時の分配。
 *
 * <p>現実の会社法に寄せつつ、分かりにくいところは簡単にしている（単元株なし・併合なし・取締役会なし）。
 * 株の動きはすべて「発行した会社の行を押さえてから」行う。名簿の合計は常に発行済株式数と一致する
 * （売りに出している分・TOB に応募している分は shares から抜いて、注文や申し込みの側で預かる）。
 */
public final class StockService {

    /** 新株の申し込みの売り手（会社が新しく発行する）。 */
    static final String NEW_ISSUE_PREFIX = "N:";

    public record Offer(long id, long companyId, String seller, String buyer, long amount, BigDecimal price,
                        BigDecimal escrow, String status, long createdAt, long expiresAt) {
        boolean newIssue() {
            return seller.startsWith(NEW_ISSUE_PREFIX);
        }
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final GovernanceService gov;
    private GroupService group;
    private final String shares;
    private final String offers;
    private final String dividends;

    public StockService(Settings settings, CompanyStorage st, CompanyService companies, GovernanceService gov) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.gov = gov;
        this.shares = st.prefix + "shares";
        this.offers = st.prefix + "share_offers";
        this.dividends = st.prefix + "dividends";
        gov.setDistributor(this::allocateResidual);
        gov.addLiquidationHook(this::onLiquidate);
        gov.register(PendingAction.Kind.DIVIDEND, this::runDividend);
        gov.register(PendingAction.Kind.ISSUE, this::runIssue);
        gov.register(PendingAction.Kind.SPLIT, this::runSplit);
        gov.register(PendingAction.Kind.STOCK_ACCEPT, this::runCompanyAccept);
    }

    public void setGroup(GroupService group) {
        this.group = group;
    }

    // ------------------------------------------------------------------ 名簿

    public long holding(Connection c, long companyId, Holder h) throws SQLException {
        Long n = st.one(c, "SELECT amount FROM " + shares + " WHERE company_id = ? AND holder = ?", rs -> rs.getLong(1),
                companyId, h.key());
        return n == null ? 0 : n;
    }

    /** 名簿を増減する。負になる操作は CompanyException。 */
    public void addShares(Connection c, long companyId, Holder h, long delta) throws SQLException {
        if (delta == 0) {
            return;
        }
        long now = holding(c, companyId, h);
        if (now + delta < 0) {
            throw new CompanyException("株が足りません（持ち株 " + now + " 株）。");
        }
        if (now + delta == 0) {
            st.exec(c, "DELETE FROM " + shares + " WHERE company_id = ? AND holder = ?", companyId, h.key());
        } else {
            st.exec(c, "INSERT INTO " + shares + " (company_id, holder, amount) VALUES (?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE amount = amount + VALUES(amount)", companyId, h.key(), delta);
        }
    }

    public List<Map.Entry<Holder, Long>> holders(Connection c, long companyId) throws SQLException {
        return st.list(c, "SELECT holder, amount FROM " + shares + " WHERE company_id = ? AND amount > 0 ORDER BY amount DESC",
                rs -> new AbstractMap.SimpleEntry<>(Holder.parse(rs.getString(1)), rs.getLong(2)), companyId);
    }

    /** 社外に出ている株（発行済 − 自己株式）。議決権・配当の分母。 */
    public long outstanding(Connection c, Company co) throws SQLException {
        return co.sharesIssued() - holding(c, co.id(), co.asHolder());
    }

    /** 1株あたりの純資産（解散したときの取り分の目安）。 */
    public BigDecimal bookValue(Connection c, Company co) throws SQLException {
        long out = outstanding(c, co);
        if (out <= 0) {
            return BigDecimal.ZERO;
        }
        return co.balance().subtract(co.depositsTotal()).max(BigDecimal.ZERO).divide(BigDecimal.valueOf(out), 2, RoundingMode.DOWN);
    }

    /** 配当に回せる額 = 自由に使える額 − 資本金（分配可能額）。 */
    public BigDecimal distributable(Company co) {
        return co.free(settings.reserveRatio).subtract(co.capital()).max(BigDecimal.ZERO);
    }

    /** 直近の約定価格（取引所）。無ければ null。 */
    public BigDecimal lastPrice(Connection c, long companyId) throws SQLException {
        return st.one(c, "SELECT price FROM " + st.prefix + "trades WHERE company_id = ? ORDER BY id DESC LIMIT 1",
                rs -> rs.getBigDecimal(1), companyId);
    }

    public String holderName(Connection c, Holder h) throws SQLException {
        if (h.isPlayer()) {
            CompanyStorage.PlayerRow p = st.player(c, h.player(), false);
            return p == null ? h.player().toString().substring(0, 8) : p.name();
        }
        Company co = st.company(c, h.company(), false);
        return co == null ? "#" + h.company() : co.display();
    }

    /** 法人になったときの最初の発行（全株を owner へ）。 */
    public void initCorporation(Connection c, Company co, Holder owner) throws SQLException {
        long initial = settings.initialShares;
        st.exec(c, "UPDATE " + st.companies + " SET shares_issued = ?, shares_authorized = ? WHERE id = ?",
                initial, initial * settings.authorizedMultiplier, co.id());
        st.exec(c, "DELETE FROM " + shares + " WHERE company_id = ?", co.id());
        addShares(c, co.id(), owner, initial);
    }

    /** 法人 → 個人事業 にできるか（株主が1人だけ）。できるなら名簿を消す。 */
    public void dropCorporation(Connection c, Company co) throws SQLException {
        List<Map.Entry<Holder, Long>> hs = holders(c, co.id());
        hs.removeIf(e -> e.getKey().equals(co.asHolder()));
        if (hs.size() > 1) {
            throw new CompanyException("株主が2人以上いるので個人事業にはできません（全株を1人が持っているときだけ）。");
        }
        if (co.listed()) {
            throw new CompanyException("上場している会社は個人事業にできません。");
        }
        st.exec(c, "DELETE FROM " + shares + " WHERE company_id = ?", co.id());
        st.exec(c, "UPDATE " + st.companies + " SET shares_issued = 0, shares_authorized = 0 WHERE id = ?", co.id());
    }

    // ------------------------------------------------------------------ 表示

    public List<String> info(UUID viewer, String tag) throws SQLException {
        return st.db.read(c -> {
            Company co = tag == null ? companies.ctx(c, viewer, null, false).co() : byTag(c, tag);
            requireCorp(co);
            List<String> out = new ArrayList<>();
            long outN = outstanding(c, co);
            BigDecimal last = lastPrice(c, co.id());
            BigDecimal book = bookValue(c, co);
            out.add(co.display() + " の株" + (co.listed() ? " §a(上場)" : " §7(非上場・譲渡には会社の承認が要る)"));
            out.add("§7発行済 §f" + co.sharesIssued() + " 株 §7/ 発行できる上限 " + co.sharesAuthorized() + " 株"
                    + "  §7自己株式 " + (co.sharesIssued() - outN) + " 株");
            out.add("§7株価: §f" + (last == null ? "取引なし" : Money.format(last)) + "  §71株あたりの純資産（解散したときの取り分の目安）: §f" + Money.format(book));
            Object[] div = st.one(c, "SELECT per_share, at FROM " + dividends + " WHERE company_id = ? ORDER BY id DESC LIMIT 1",
                    rs -> new Object[] {rs.getBigDecimal(1), rs.getLong(2)}, co.id());
            if (div != null) {
                BigDecimal per = (BigDecimal) div[0];
                String yield = last != null && last.signum() > 0
                        ? "（利回り " + per.multiply(new BigDecimal(100)).divide(last, 2, RoundingMode.DOWN).toPlainString() + "%）" : "";
                out.add("§7直近の配当: §f1株 " + per.setScale(2, RoundingMode.DOWN).toPlainString() + " §7" + Views.time((Long) div[1], settings.zone) + yield);
            } else {
                out.add("§7配当: §fまだありません");
            }
            out.add("§7配当に回せる額（分配可能額）: §f" + Money.format(distributable(co)));
            int i = 0;
            for (Map.Entry<Holder, Long> e : holders(c, co.id())) {
                if (i++ >= 8) {
                    break;
                }
                String pct = outN <= 0 ? "-" : BigDecimal.valueOf(e.getValue()).multiply(new BigDecimal(100))
                        .divide(BigDecimal.valueOf(co.sharesIssued()), 2, RoundingMode.DOWN).toPlainString();
                boolean treasury = e.getKey().equals(co.asHolder());
                out.add("§f" + holderName(c, e.getKey()) + " §7" + e.getValue() + " 株（" + pct + "%）" + (treasury ? " §8自己株式" : ""));
            }
            out.add("§81株を持つと: 配当を株数に応じて受け取れる／株主総会で1株1票／解散したら残った財産を株数で分ける");
            return out;
        });
    }

    public List<String> portfolio(UUID uuid, boolean asCompany) throws SQLException {
        return st.db.read(c -> {
            Holder h = asCompany ? companies.ctx(c, uuid, null, false).co().asHolder() : Holder.player(uuid);
            List<String> out = new ArrayList<>();
            out.add((asCompany ? holderName(c, h) : "あなた") + " の持ち株");
            for (Object[] r : st.list(c, "SELECT company_id, amount FROM " + shares + " WHERE holder = ? ORDER BY amount DESC",
                    rs -> new Object[] {rs.getLong(1), rs.getLong(2)}, h.key())) {
                Company co = st.company(c, (Long) r[0], false);
                BigDecimal last = lastPrice(c, co.id());
                out.add("§f" + co.display() + " §7" + r[1] + " 株（" + BigDecimal.valueOf((Long) r[1]).multiply(new BigDecimal(100))
                        .divide(BigDecimal.valueOf(Math.max(1, co.sharesIssued())), 2, RoundingMode.DOWN).toPlainString() + "%）"
                        + (last != null ? " §7時価 " + Money.format(last.multiply(BigDecimal.valueOf((Long) r[1]))) : ""));
            }
            if (out.size() == 1) {
                out.add("§7ありません。");
            }
            return out;
        });
    }

    // ------------------------------------------------------------------ 相対取引（非上場）

    /**
     * 売りの申し込み。seller の株は申し込みの側で預かる（二重に申し込めないように）。
     * 上場している会社の株は取引所で売買する。
     */
    public long offer(UUID actor, boolean asCompany, String tag, String buyerSpec, long amount, BigDecimal price, long now)
            throws SQLException {
        if (amount <= 0) {
            throw new CompanyException("株数は 1 以上にしてください。");
        }
        return st.db.tx(c -> {
            Holder seller = actorHolder(c, actor, asCompany);
            Company co = st.company(c, byTag(c, tag).id(), true);
            requireCorp(co);
            if (co.listed()) {
                throw new CompanyException(co.display() + " は上場しているので、取引所で売買してください（/company market）。");
            }
            Holder buyer = parseHolder(c, buyerSpec);
            if (buyer.equals(seller)) {
                throw new CompanyException("自分には売れません。");
            }
            addShares(c, co.id(), seller, -amount);
            long id = st.insert(c, "INSERT INTO " + offers + " (company_id, seller, buyer, amount, price, escrow, status, created_at, expires_at)"
                            + " VALUES (?, ?, ?, ?, ?, 0, 'OFFERED', ?, ?)", co.id(), seller.key(), buyer.key(), amount, price,
                    now, now + settings.offerMillis);
            notifyHolder(c, buyer, co.id(), holderName(c, seller) + " から " + co.display() + " の株 " + amount + " 株を "
                    + Money.format(price) + " で買う申し込みが来ています。/company stock accept " + id
                    + (buyer.isCompany() ? " -c" : "") + "（" + GovernanceService.hours(settings.offerMillis) + "以内）", now);
            return id;
        });
    }

    /** 買い手が承諾する。プレイヤーは代金を払い済み（escrow）。会社は24時間の猶予つきの申請になる。 */
    public String accept(UUID actor, boolean asCompany, long offerId, BigDecimal paid, long now) throws SQLException {
        return st.db.tx(c -> {
            Offer o = offer(c, offerId, true);
            Holder me = actorHolder(c, actor, asCompany);
            if (o == null || !o.buyer().equals(me.key()) || !o.status().equals("OFFERED") || o.expiresAt() <= now) {
                throw new CompanyException("承諾できる申し込みではありません（#" + offerId + "）。");
            }
            if (me.isCompany()) {
                Company buyerCo = st.company(c, me.company(), true);
                Member m = st.member(c, buyerCo.id(), actor);
                long id = gov.request(c, buyerCo, m, PendingAction.Kind.STOCK_ACCEPT, String.valueOf(offerId),
                        "株の購入（申し込み #" + offerId + "、" + o.amount() + " 株・" + Money.format(o.price()) + "）", now);
                return "会社による株の購入は重大操作です。申請しました（#" + id + "、" + GovernanceService.hours(settings.pendingMillis) + "後）。";
            }
            if (paid.compareTo(o.price()) != 0) {
                throw new CompanyException("代金が合いません。");
            }
            return acceptPaid(c, o, me, now);
        });
    }

    /** 代金を預かったあとの処理。新株ならその場で発行、譲渡なら発行会社の承認待ちにする。 */
    private String acceptPaid(Connection c, Offer o, Holder buyer, long now) throws SQLException {
        Company co = st.company(c, o.companyId(), true);
        if (buyer.isCompany() && group != null) {
            group.checkAcquisition(c, buyer.company(), co, holding(c, co.id(), buyer) + o.amount(), now);
        }
        if (o.newIssue()) {
            if (co.sharesIssued() + o.amount() > co.sharesAuthorized()) {
                throw new CompanyException("発行できる上限を超えます。");
            }
            st.exec(c, "UPDATE " + offers + " SET status = 'DONE', escrow = ? WHERE id = ?", o.price(), o.id());
            st.exec(c, "UPDATE " + st.companies + " SET shares_issued = shares_issued + ?, capital = capital + ? WHERE id = ?",
                    o.amount(), o.price().divide(new BigDecimal(2), 2, RoundingMode.DOWN), co.id());
            long before = holding(c, co.id(), buyer);
            addShares(c, co.id(), buyer, o.amount());
            st.moveMoney(c, st.company(c, co.id(), true), o.price(), now, buyer.player(), LedgerKind.ISSUE,
                    "新株 " + o.amount() + " 株（" + holderName(c, buyer) + "）");
            String text = co.display() + " が新株 " + o.amount() + " 株を " + holderName(c, buyer) + " に発行しました（"
                    + Money.format(o.price()) + "）。";
            st.noticeOfficers(c, co.id(), text, now);
            st.news(c, co.id(), "ISSUE", text, now);
            if (group != null) {
                group.afterHoldingChange(c, st.company(c, co.id(), true), buyer, before, now);
            }
            return "新株 " + o.amount() + " 株を受け取りました。";
        }
        st.exec(c, "UPDATE " + offers + " SET status = 'ACCEPTED', escrow = ? WHERE id = ?", o.price(), o.id());
        st.noticeOfficers(c, co.id(), co.display() + " の株の譲渡（#" + o.id() + "、" + o.amount() + " 株、"
                + holderName(c, Holder.parse(o.seller())) + " → " + holderName(c, buyer) + "）の承認が要ります。"
                + "/company stock approve " + o.id() + " か reject " + o.id(), now);
        return "承諾しました。代金 " + Money.format(o.price()) + " を預かりました。" + co.display()
                + " の社長・副社長が承認すると成立します（譲渡制限）。";
    }

    /** 発行会社の役員が譲渡を承認・拒否する。 */
    public List<Payout> decide(UUID actor, long offerId, boolean approve, long now) throws SQLException {
        return st.db.tx(c -> {
            Offer o = offer(c, offerId, true);
            if (o == null || !o.status().equals("ACCEPTED")) {
                throw new CompanyException("承認待ちの申し込みではありません（#" + offerId + "）。");
            }
            Company co = st.company(c, o.companyId(), true);
            Member m = st.member(c, co.id(), actor);
            if (!GovernanceService.isOfficer(co, m)) {
                throw new CompanyException(co.display() + " の社長・副社長だけが承認できます。");
            }
            List<Payout> payouts = new ArrayList<>();
            Holder seller = Holder.parse(o.seller());
            Holder buyer = Holder.parse(o.buyer());
            if (!approve) {
                refundOffer(c, o, now, payouts, "譲渡が承認されませんでした");
                return payouts;
            }
            if (buyer.isCompany() && group != null) {
                group.checkAcquisition(c, buyer.company(), co, holding(c, co.id(), buyer) + o.amount(), now);
            }
            long before = holding(c, co.id(), buyer);
            addShares(c, co.id(), buyer, o.amount());
            pay(c, seller, o.escrow(), co.id(), LedgerKind.SHARE_SALE, "株の売却 " + co.display() + " " + o.amount() + " 株", now, payouts);
            st.exec(c, "UPDATE " + offers + " SET status = 'DONE' WHERE id = ?", o.id());
            notifyHolder(c, seller, co.id(), co.display() + " の株 " + o.amount() + " 株の譲渡が承認されました。代金 "
                    + Money.format(o.escrow()) + " を受け取りました。", now);
            notifyHolder(c, buyer, co.id(), co.display() + " の株 " + o.amount() + " 株があなたのものになりました。", now);
            if (group != null) {
                group.afterHoldingChange(c, co, buyer, before, now);
            }
            return payouts;
        });
    }

    /** 売り手（OFFERED / ACCEPTED）か買い手（ACCEPTED）が取り下げる。 */
    public List<Payout> cancel(UUID actor, boolean asCompany, long offerId, long now) throws SQLException {
        return st.db.tx(c -> {
            Offer o = offer(c, offerId, true);
            Holder me = actorHolder(c, actor, asCompany);
            if (o == null || !(o.status().equals("OFFERED") || o.status().equals("ACCEPTED"))
                    || !(o.seller().equals(me.key()) || o.buyer().equals(me.key()))) {
                throw new CompanyException("取り下げられる申し込みではありません（#" + offerId + "）。");
            }
            List<Payout> payouts = new ArrayList<>();
            refundOffer(c, o, now, payouts, "取り下げ");
            return payouts;
        });
    }

    /** 申し込みを終わらせて、預かっていた株と代金を返す。 */
    private void refundOffer(Connection c, Offer o, long now, List<Payout> payouts, String why) throws SQLException {
        if (!o.newIssue()) {
            addShares(c, o.companyId(), Holder.parse(o.seller()), o.amount());
        }
        if (o.escrow().signum() > 0) {
            pay(c, Holder.parse(o.buyer()), o.escrow(), o.companyId(), LedgerKind.REFUND, "株の代金の返金（#" + o.id() + "）", now, payouts);
        }
        st.exec(c, "UPDATE " + offers + " SET status = 'CANCELLED' WHERE id = ?", o.id());
        if (!o.newIssue()) {
            notifyHolder(c, Holder.parse(o.seller()), o.companyId(), "株の申し込み #" + o.id() + " は終わりました（" + why + "）。株を戻しました。", now);
        }
        notifyHolder(c, Holder.parse(o.buyer()), o.companyId(), "株の申し込み #" + o.id() + " は終わりました（" + why + "）。"
                + (o.escrow().signum() > 0 ? "代金を返しました。" : ""), now);
    }

    public List<Payout> expireOffers(long now) throws SQLException {
        List<Payout> payouts = new ArrayList<>();
        List<Long> ids = st.db.read(c -> st.list(c, "SELECT id FROM " + offers + " WHERE status IN ('OFFERED', 'ACCEPTED') AND expires_at <= ?",
                rs -> rs.getLong(1), now));
        for (long id : ids) {
            payouts.addAll(st.db.tx(c -> {
                List<Payout> out = new ArrayList<>();
                Offer o = offer(c, id, true);
                if (o != null && (o.status().equals("OFFERED") || o.status().equals("ACCEPTED")) && o.expiresAt() <= now) {
                    refundOffer(c, o, now, out, "期限切れ");
                }
                return out;
            }));
        }
        return payouts;
    }

    public List<String> offers(UUID uuid, boolean asCompany) throws SQLException {
        return st.db.read(c -> {
            Holder me = actorHolder(c, uuid, asCompany);
            List<String> out = new ArrayList<>();
            out.add("株の申し込み");
            for (Offer o : st.list(c, "SELECT * FROM " + offers + " WHERE (seller = ? OR buyer = ?) AND status IN ('OFFERED', 'ACCEPTED')"
                    + " ORDER BY id DESC LIMIT 20", this::mapOffer, me.key(), me.key())) {
                Company co = st.company(c, o.companyId(), false);
                String seller = o.newIssue() ? co.display() + "（新株）" : holderName(c, Holder.parse(o.seller()));
                out.add("§e#" + o.id() + " §f" + co.display() + " " + o.amount() + " 株 " + Money.format(o.price()) + " §7"
                        + seller + " → " + holderName(c, Holder.parse(o.buyer())) + " §f"
                        + (o.status().equals("OFFERED") ? "返事待ち" : "会社の承認待ち"));
            }
            // 自分が役員の会社で承認待ちのもの
            for (Company co : st.companiesOf(c, uuid)) {
                for (Offer o : st.list(c, "SELECT * FROM " + offers + " WHERE company_id = ? AND status = 'ACCEPTED'", this::mapOffer, co.id())) {
                    out.add("§6承認待ち #" + o.id() + " §f" + co.display() + " " + o.amount() + " 株 → /company stock approve|reject " + o.id());
                }
            }
            if (out.size() == 1) {
                out.add("§7ありません。");
            }
            return out;
        });
    }

    // ------------------------------------------------------------------ 配当

    public long declareDividend(UUID actor, String tag, BigDecimal total, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = officerCtx(c, actor, tag);
            requireCorp(x.co());
            if (distributable(x.co()).compareTo(total) < 0) {
                throw new CompanyException("配当に回せるのは " + Money.format(distributable(x.co())) + " までです（自由に使える額 − 資本金）。");
            }
            return gov.request(c, x.co(), x.me(), PendingAction.Kind.DIVIDEND, total.toPlainString(),
                    "配当 合計 " + Money.format(total), now);
        });
    }

    private String runDividend(Connection c, Company co, PendingAction p, long now, List<Payout> payouts) throws SQLException {
        BigDecimal total = new BigDecimal(p.payload());
        if (distributable(co).compareTo(total) < 0) {
            return "配当に回せる額が足りません";
        }
        long outN = outstanding(c, co);
        if (outN <= 0) {
            return "社外の株がありません";
        }
        BigDecimal per = total.divide(BigDecimal.valueOf(outN), 6, RoundingMode.DOWN);
        BigDecimal paid = BigDecimal.ZERO;
        List<Map.Entry<Holder, BigDecimal>> plan = new ArrayList<>();
        for (Map.Entry<Holder, Long> e : holders(c, co.id())) {
            if (e.getKey().equals(co.asHolder())) {
                continue;
            }
            BigDecimal amt = per.multiply(BigDecimal.valueOf(e.getValue())).setScale(2, RoundingMode.DOWN);
            if (amt.signum() > 0) {
                plan.add(new AbstractMap.SimpleEntry<>(e.getKey(), amt));
                paid = paid.add(amt);
            }
        }
        st.moveMoney(c, st.company(c, co.id(), true), paid.negate(), now, null, LedgerKind.DIVIDEND_OUT,
                "配当 1株 " + per.setScale(2, RoundingMode.DOWN).toPlainString());
        for (Map.Entry<Holder, BigDecimal> e : plan) {
            pay(c, e.getKey(), e.getValue(), co.id(), LedgerKind.DIVIDEND_IN, "配当（" + co.display() + "）", now, payouts);
            notifyHolder(c, e.getKey(), co.id(), co.display() + " から配当 " + Money.format(e.getValue()) + " を受け取りました。", now);
        }
        st.exec(c, "INSERT INTO " + dividends + " (company_id, at, per_share, total, shares) VALUES (?, ?, ?, ?, ?)",
                co.id(), now, per, paid, outN);
        st.news(c, co.id(), "DIVIDEND", co.display() + " が配当を出しました（1株 " + per.setScale(2, RoundingMode.DOWN).toPlainString()
                + "、合計 " + Money.format(paid) + "）。", now);
        return null;
    }

    // ------------------------------------------------------------------ 新株発行・分割・自己株式

    /** 第三者割当。時価（非上場は1株の純資産）の 90% を下回るなら株主総会の特別決議が要る。 */
    public long requestIssue(UUID actor, String tag, String targetSpec, long amount, BigDecimal pricePerShare, long now)
            throws SQLException {
        return st.db.tx(c -> {
            Ctx x = officerCtx(c, actor, tag);
            Company co = x.co();
            requireCorp(co);
            checkIssue(c, co, amount, pricePerShare, false);
            Holder target = parseHolder(c, targetSpec);
            return gov.request(c, co, x.me(), PendingAction.Kind.ISSUE, target.key() + "|" + amount + "|" + pricePerShare.toPlainString(),
                    "新株 " + amount + " 株を 1株 " + Money.format(pricePerShare) + " で " + holderName(c, target) + " に割り当て", now);
        });
    }

    void checkIssue(Connection c, Company co, long amount, BigDecimal pricePerShare, boolean approvedByMeeting) throws SQLException {
        if (amount <= 0) {
            throw new CompanyException("株数は 1 以上にしてください。");
        }
        if (co.sharesIssued() + amount > co.sharesAuthorized()) {
            throw new CompanyException("発行できる上限（" + co.sharesAuthorized() + " 株）を超えます。上限を上げるには株主総会の特別決議が要ります。");
        }
        BigDecimal ref = co.listed() && lastPrice(c, co.id()) != null ? lastPrice(c, co.id()) : bookValue(c, co);
        if (!approvedByMeeting && pricePerShare.compareTo(ref.multiply(settings.discountIssueLine)) < 0) {
            throw new CompanyException("1株 " + Money.format(pricePerShare) + " は基準（" + Money.format(ref)
                    + "）より大きく安いので、株主総会の特別決議が要ります: /company meeting propose discountissue <相手> <株数> <1株の値段>");
        }
    }

    private String runIssue(Connection c, Company co, PendingAction p, long now, List<Payout> payouts) throws SQLException {
        String[] parts = p.payload().split("\\|");
        try {
            createIssueOffer(c, co, Holder.parse(parts[0]), Long.parseLong(parts[1]), new BigDecimal(parts[2]), false, now);
            return null;
        } catch (CompanyException e) {
            return e.getMessage();
        }
    }

    /** 新株の申し込みを作る（相手が承諾して払うと発行される）。 */
    long createIssueOffer(Connection c, Company co, Holder target, long amount, BigDecimal pricePerShare, boolean byMeeting, long now)
            throws SQLException {
        checkIssue(c, co, amount, pricePerShare, byMeeting);
        BigDecimal total = pricePerShare.multiply(BigDecimal.valueOf(amount)).setScale(2, RoundingMode.DOWN);
        long id = st.insert(c, "INSERT INTO " + offers + " (company_id, seller, buyer, amount, price, escrow, status, created_at, expires_at)"
                        + " VALUES (?, ?, ?, ?, ?, 0, 'OFFERED', ?, ?)", co.id(), NEW_ISSUE_PREFIX + co.id(), target.key(), amount, total,
                now, now + settings.offerMillis);
        notifyHolder(c, target, co.id(), co.display() + " から新株 " + amount + " 株（" + Money.format(total) + "）の割り当てが来ています。"
                + "/company stock accept " + id + (target.isCompany() ? " -c" : ""), now);
        return id;
    }

    public long requestSplit(UUID actor, String tag, int ratio, long now) throws SQLException {
        if (ratio < 2 || ratio > 10) {
            throw new CompanyException("分割は 2〜10 倍です。");
        }
        return st.db.tx(c -> {
            Ctx x = officerCtx(c, actor, tag);
            requireCorp(x.co());
            return gov.request(c, x.co(), x.me(), PendingAction.Kind.SPLIT, String.valueOf(ratio),
                    "株式分割（1株を " + ratio + " 株に）", now);
        });
    }

    /** 分割の前に片づけるもの（取引所の注文など）。 */
    public interface SplitHook {
        void beforeSplit(Connection c, Company co, int ratio, long now, List<Payout> payouts) throws SQLException;
    }

    private final List<SplitHook> splitHooks = new ArrayList<>();

    public void addSplitHook(SplitHook h) {
        splitHooks.add(h);
    }

    private String runSplit(Connection c, Company co, PendingAction p, long now, List<Payout> payouts) throws SQLException {
        int ratio = Integer.parseInt(p.payload());
        for (SplitHook h : splitHooks) {
            h.beforeSplit(c, co, ratio, now, payouts);
        }
        st.exec(c, "UPDATE " + shares + " SET amount = amount * ? WHERE company_id = ?", ratio, co.id());
        st.exec(c, "UPDATE " + offers + " SET amount = amount * ? WHERE company_id = ? AND status IN ('OFFERED', 'ACCEPTED')", ratio, co.id());
        st.exec(c, "UPDATE " + st.companies + " SET shares_issued = shares_issued * ?, shares_authorized = shares_authorized * ?,"
                + " base_price = base_price / ? WHERE id = ?", ratio, ratio, ratio, co.id());
        st.news(c, co.id(), "SPLIT", co.display() + " が株式分割を行いました（1株 → " + ratio + " 株）。", now);
        return null;
    }

    /** 自己株式の消却。 */
    public String retire(UUID actor, String tag, long amount) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = officerCtx(c, actor, tag);
            requireCorp(x.co());
            addShares(c, x.co().id(), x.co().asHolder(), -amount);
            st.exec(c, "UPDATE " + st.companies + " SET shares_issued = shares_issued - ? WHERE id = ?", amount, x.co().id());
            return "自己株式 " + amount + " 株を消却しました。";
        });
    }

    private String runCompanyAccept(Connection c, Company co, PendingAction p, long now, List<Payout> payouts) throws SQLException {
        long offerId = Long.parseLong(p.payload());
        Offer o = offer(c, offerId, true);
        if (o == null || !o.status().equals("OFFERED") || !o.buyer().equals(co.asHolder().key()) || o.expiresAt() <= now) {
            return "申し込みがもう有効ではありません";
        }
        boolean own = o.companyId() == co.id();
        BigDecimal limit = own ? distributable(co) : co.free(settings.reserveRatio);
        if (limit.compareTo(o.price()) < 0) {
            return own ? "自己株式の取得に使える額（分配可能額）が足りません" : "自由に使える残高が足りません";
        }
        try {
            st.moveMoney(c, co, o.price().negate(), now, p.requestedBy(), LedgerKind.SHARE_BUY, "株の購入（申し込み #" + offerId + "）");
            acceptPaid(c, o, co.asHolder(), now);
            return null;
        } catch (CompanyException e) {
            return e.getMessage();
        }
    }

    // ------------------------------------------------------------------ 清算

    /** 残余財産を株主へ株数で分ける（自己株式を除く）。端数は一番多く持つ株主へ。 */
    private List<Map.Entry<Holder, BigDecimal>> allocateResidual(Connection c, Company co, BigDecimal amount) throws SQLException {
        List<Map.Entry<Holder, Long>> hs = holders(c, co.id());
        hs.removeIf(e -> e.getKey().equals(co.asHolder()));
        long total = hs.stream().mapToLong(Map.Entry::getValue).sum();
        List<Map.Entry<Holder, BigDecimal>> out = new ArrayList<>();
        if (total <= 0) {
            return out;
        }
        BigDecimal given = BigDecimal.ZERO;
        for (Map.Entry<Holder, Long> e : hs) {
            BigDecimal a = amount.multiply(BigDecimal.valueOf(e.getValue())).divide(BigDecimal.valueOf(total), 2, RoundingMode.DOWN);
            out.add(new AbstractMap.SimpleEntry<>(e.getKey(), a));
            given = given.add(a);
        }
        BigDecimal rest = amount.subtract(given);
        if (rest.signum() > 0 && !out.isEmpty()) {
            Map.Entry<Holder, BigDecimal> top = out.get(0);
            top.setValue(top.getValue().add(rest));
        }
        st.exec(c, "DELETE FROM " + shares + " WHERE company_id = ?", co.id());
        return out;
    }

    /** 解散する会社の片づけ: 申し込みを返し、他社の持ち株は発行会社の自己株式に戻す（無償）。 */
    private void onLiquidate(Connection c, Company co, long now, List<Payout> payouts) throws SQLException {
        for (Offer o : st.list(c, "SELECT * FROM " + offers + " WHERE (company_id = ? OR seller = ? OR buyer = ?)"
                + " AND status IN ('OFFERED', 'ACCEPTED') FOR UPDATE", this::mapOffer, co.id(), co.asHolder().key(), co.asHolder().key())) {
            refundOffer(c, o, now, payouts, "会社の解散");
        }
        for (Object[] r : st.list(c, "SELECT company_id, amount FROM " + shares + " WHERE holder = ? AND company_id <> ?",
                rs -> new Object[] {rs.getLong(1), rs.getLong(2)}, co.asHolder().key(), co.id())) {
            long target = (Long) r[0];
            long amount = (Long) r[1];
            addShares(c, target, co.asHolder(), -amount);
            addShares(c, target, Holder.company(target), amount);
            st.noticeOfficers(c, target, co.display() + " の解散で、同社が持っていた貴社の株 " + amount + " 株が自己株式になりました。", now);
        }
    }

    // ------------------------------------------------------------------ 補助

    /** プレイヤーか会社にお金を渡す。会社ならこの中で口座に入れる。 */
    void pay(Connection c, Holder to, BigDecimal amount, long companyId, LedgerKind companyKind, String memo, long now,
             List<Payout> payouts) throws SQLException {
        if (amount.signum() <= 0) {
            return;
        }
        if (to.isPlayer()) {
            payouts.add(new Payout(companyId, to.player(), amount, false, memo));
        } else {
            gov.credit(c, to.company(), amount, now, null, companyKind, memo);
        }
    }

    void notifyHolder(Connection c, Holder h, long companyId, String text, long now) throws SQLException {
        if (h.isPlayer()) {
            st.notice(c, h.player(), companyId, text, now);
        } else {
            st.noticeOfficers(c, h.company(), text, now);
        }
    }

    public Offer viewOffer(long id) throws SQLException {
        Offer o = st.db.read(c -> offer(c, id, false));
        if (o == null) {
            throw new CompanyException("申し込み #" + id + " はありません。");
        }
        return o;
    }

    Offer offer(Connection c, long id, boolean lock) throws SQLException {
        return st.one(c, "SELECT * FROM " + offers + " WHERE id = ?" + (lock ? " FOR UPDATE" : ""), this::mapOffer, id);
    }

    private Offer mapOffer(java.sql.ResultSet rs) throws SQLException {
        return new Offer(rs.getLong("id"), rs.getLong("company_id"), rs.getString("seller"), rs.getString("buyer"),
                rs.getLong("amount"), rs.getBigDecimal("price"), rs.getBigDecimal("escrow"), rs.getString("status"),
                rs.getLong("created_at"), rs.getLong("expires_at"));
    }

    /** 自分（プレイヤー）か、-c のとき操作対象の会社（役員だけ）。 */
    public Holder actorHolder(Connection c, UUID actor, boolean asCompany) throws SQLException {
        if (!asCompany) {
            return Holder.player(actor);
        }
        Ctx x = companies.ctx(c, actor, null, false);
        if (!x.officer()) {
            throw new CompanyException("会社として操作できるのは社長・副社長だけです。");
        }
        return x.co().asHolder();
    }

    /** 「名前」か「company:タグ」。 */
    public Holder parseHolder(Connection c, String spec) throws SQLException {
        if (spec.toLowerCase(Locale.ROOT).startsWith("company:") || spec.startsWith("会社:")) {
            return byTag(c, spec.substring(spec.indexOf(':') + 1)).asHolder();
        }
        CompanyStorage.PlayerRow p = st.playerByName(c, spec);
        if (p == null) {
            throw new CompanyException(spec + " は見つかりません（会社なら company:タグ）。");
        }
        return Holder.player(p.uuid());
    }

    Company byTag(Connection c, String tag) throws SQLException {
        Company co = st.companyByTag(c, tag.toUpperCase(Locale.ROOT));
        if (co == null) {
            throw new CompanyException("タグ " + tag + " の会社はありません。");
        }
        return co;
    }

    private Ctx officerCtx(Connection c, UUID actor, String tag) throws SQLException {
        Ctx x = companies.ctx(c, actor, tag, true);
        if (!x.officer()) {
            throw new CompanyException("社長・副社長（または社長代行）だけができる操作です。");
        }
        if (x.co().status() != CompanyStatus.ACTIVE || x.co().suspended(System.currentTimeMillis())) {
            throw new CompanyException("休眠中・業務停止中はできません。");
        }
        return x;
    }

    static void requireCorp(Company co) {
        if (!co.isCorporation()) {
            throw new CompanyException(co.display() + " は個人事業なので株がありません。");
        }
    }
}
