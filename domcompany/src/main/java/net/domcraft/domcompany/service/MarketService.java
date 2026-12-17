package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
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
 * 取引所（上場した会社の株）・上場と上場廃止・公募・TOB・決算。
 *
 * <ul>
 *   <li>注文はその日限り（日付が変わると取り消して返す）。値段の良い順、同じ値段なら早い順に約定する</li>
 *   <li>1日の値動きは前日終値の ±30% まで（値幅制限）</li>
 *   <li>自分の売りと買いは約定させない。役員は自社に猶予中の重大操作があるあいだ売買できない（インサイダー）</li>
 *   <li>1/3 を超えて持つ買いは約定させない（TOB が要る）</li>
 *   <li>手数料は売り手の受取から引く（消滅）</li>
 * </ul>
 * 約定は「その会社の行を押さえて」行うので、3台から同時に注文が来ても順番に処理される。
 */
public final class MarketService {

    /** 公募（会社が新株を売りに出す）の注文の持ち主。 */
    private static final String ISSUER = "N:";

    public record Order(long id, long companyId, String holder, String side, BigDecimal price, long qty, long remaining,
                        BigDecimal escrow, String status, long createdAt) {
        boolean buy() {
            return side.equals("BUY");
        }
    }

    /** 注文の結果。 */
    public record Placed(long orderId, long filled, BigDecimal avgPrice, String note, List<Payout> payouts) {
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final GovernanceService gov;
    private final StockService stocks;
    private final GroupService group;
    private final String orders;
    private final String trades;
    private final String prices;
    private final String tobs;
    private final String tenders;
    private final String reports;

    public MarketService(Settings settings, CompanyStorage st, CompanyService companies, GovernanceService gov,
                         StockService stocks, GroupService group) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.gov = gov;
        this.stocks = stocks;
        this.group = group;
        this.orders = st.prefix + "orders";
        this.trades = st.prefix + "trades";
        this.prices = st.prefix + "prices";
        this.tobs = st.prefix + "tobs";
        this.tenders = st.prefix + "tob_tenders";
        this.reports = st.prefix + "reports";
        gov.register(PendingAction.Kind.ORDER_BUY, this::runCompanyBuy);
        gov.register(PendingAction.Kind.OFFERING, this::runOffering);
        gov.register(PendingAction.Kind.TOB_LAUNCH, this::runCompanyTob);
        gov.addLiquidationHook(this::onLiquidate);
        stocks.addSplitHook((c, co, ratio, now, payouts) -> cancelAll(c, co, now, payouts, "株式分割"));
    }

    // ------------------------------------------------------------------ 値段

    String today(long now) {
        return LocalDate.ofInstant(Instant.ofEpochMilli(now), settings.zone).toString();
    }

    /** 値幅の基準（前日までの最後の終値。無ければ上場時の基準値、それも無ければ1株の純資産）。 */
    public BigDecimal basePrice(Connection c, Company co, long now) throws SQLException {
        BigDecimal close = st.one(c, "SELECT close FROM " + prices + " WHERE company_id = ? AND day < ? ORDER BY day DESC LIMIT 1",
                rs -> rs.getBigDecimal(1), co.id(), today(now));
        if (close != null && close.signum() > 0) {
            return close;
        }
        BigDecimal base = st.one(c, "SELECT base_price FROM " + st.companies + " WHERE id = ?", rs -> rs.getBigDecimal(1), co.id());
        if (base != null && base.signum() > 0) {
            return base;
        }
        BigDecimal book = stocks.bookValue(c, co);
        return book.signum() > 0 ? book : BigDecimal.ONE;
    }

    BigDecimal upper(BigDecimal base) {
        return base.multiply(BigDecimal.ONE.add(settings.priceBand)).setScale(2, RoundingMode.DOWN);
    }

    BigDecimal lower(BigDecimal base) {
        return base.multiply(BigDecimal.ONE.subtract(settings.priceBand)).setScale(2, RoundingMode.UP).max(new BigDecimal("0.01"));
    }

    private void checkBand(Connection c, Company co, BigDecimal price, long now) throws SQLException {
        BigDecimal base = basePrice(c, co, now);
        if (price.compareTo(upper(base)) > 0 || price.compareTo(lower(base)) < 0) {
            throw new CompanyException("今日の値幅は " + Money.format(lower(base)) + "〜" + Money.format(upper(base)) + " です（前日終値 "
                    + Money.format(base) + " の ±" + settings.priceBand.multiply(new BigDecimal(100)).stripTrailingZeros().toPlainString() + "%）。");
        }
    }

    // ------------------------------------------------------------------ 注文

    /** 買いの預かり額を決める（指値 × 株数、成行は上限 × 株数）。メインスレッドで引く前に呼ぶ。 */
    public BigDecimal buyEscrow(String tag, long qty, BigDecimal limit, long now) throws SQLException {
        return st.db.read(c -> {
            Company co = listedByTag(c, tag);
            BigDecimal px = limit != null ? limit : upper(basePrice(c, co, now));
            return px.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.UP);
        });
    }

    /**
     * 注文を出す。買いのプレイヤーは escrow を払い済み。会社の買いは猶予つきの申請にする（返り値の orderId が 0）。
     * limit が null なら成行（残りはその場で取り消す）。
     */
    public Placed place(UUID actor, boolean asCompany, String tag, boolean buy, long qty, BigDecimal limit, BigDecimal escrow,
                        long now) throws SQLException {
        if (qty <= 0) {
            throw new CompanyException("株数は 1 以上にしてください。");
        }
        return st.db.tx(c -> {
            Company co = st.company(c, listedByTag(c, tag).id(), true);
            Holder h = stocks.actorHolder(c, actor, asCompany);
            requireTradable(c, co, h, actor, now);
            if (limit != null) {
                checkBand(c, co, limit, now);
            }
            if (buy && h.isCompany()) {
                Company me = st.company(c, h.company(), true);
                Member m = st.member(c, me.id(), actor);
                long id = gov.request(c, me, m, PendingAction.Kind.ORDER_BUY,
                        co.id() + "|" + qty + "|" + (limit == null ? "M" : limit.toPlainString()),
                        co.display() + " の株 " + qty + " 株の買い注文（" + (limit == null ? "成行" : "指値 " + Money.format(limit)) + "）", now);
                return new Placed(0, 0, null, "会社の買い注文は重大操作です。申請しました（#" + id + "）。", List.of());
            }
            if (!buy) {
                stocks.addShares(c, co.id(), h, -qty);
            }
            long id = st.insert(c, "INSERT INTO " + orders + " (company_id, holder, side, price, qty, remaining, escrow, status, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?)", co.id(), h.key(), buy ? "BUY" : "SELL", limit, qty, qty,
                    buy ? escrow : BigDecimal.ZERO, now);
            List<Payout> payouts = new ArrayList<>();
            return match(c, co, id, now, payouts);
        });
    }

    private void requireTradable(Connection c, Company co, Holder h, UUID actor, long now) throws SQLException {
        if (co.status() != CompanyStatus.ACTIVE) {
            throw new CompanyException(co.display() + " はいま売買できません（" + co.status().label() + "）。");
        }
        if (h.isCompany() && h.company() == co.id()) {
            return;
        }
        // インサイダー: 役員は、自社に猶予中の重大操作（＝未実行の重要事実）があるあいだ売買できない
        Member m = st.member(c, co.id(), actor);
        if (GovernanceService.isOfficer(co, m) && !st.pendingOf(c, co.id()).isEmpty()) {
            throw new CompanyException("役員は、自社に猶予中の重大操作があるあいだ自社株を売買できません（インサイダー取引の防止）。");
        }
    }

    /** 1件の注文を、反対側の注文と約定させる。 */
    private Placed match(Connection c, Company co, long orderId, long now, List<Payout> payouts) throws SQLException {
        Order in = order(c, orderId, true);
        long filled = 0;
        BigDecimal value = BigDecimal.ZERO;
        String note = null;
        while (in.remaining() > 0) {
            Order rest = st.one(c, "SELECT * FROM " + orders + " WHERE company_id = ? AND side = ? AND status = 'OPEN' AND holder <> ?"
                            + (in.buy() ? (in.price() == null ? "" : " AND price <= ?") + " ORDER BY price ASC, id ASC"
                            : (in.price() == null ? "" : " AND price >= ?") + " ORDER BY price DESC, id ASC")
                            + " LIMIT 1 FOR UPDATE", this::mapOrder,
                    in.price() == null ? new Object[] {co.id(), in.buy() ? "SELL" : "BUY", in.holder()}
                            : new Object[] {co.id(), in.buy() ? "SELL" : "BUY", in.holder(), in.price()});
            if (rest == null) {
                break;
            }
            Order buyO = in.buy() ? in : rest;
            Order sellO = in.buy() ? rest : in;
            BigDecimal px = rest.price();
            long qty = Math.min(in.remaining(), rest.remaining());
            // 買い手の預かりで払える数
            long affordable = buyO.escrow().divide(px, 0, RoundingMode.DOWN).longValue();
            qty = Math.min(qty, affordable);
            String buyerKey = buyO.holder();
            Holder buyer = buyerKey.startsWith(ISSUER) ? null : Holder.parse(buyerKey);
            if (buyer != null && !(buyer.isCompany() && buyer.company() == co.id())) {
                long out = stocks.outstanding(c, co);
                long have = stocks.holding(c, co.id(), buyer);
                long cap = BigDecimal.valueOf(out).multiply(settings.tobThreshold).setScale(0, RoundingMode.DOWN).longValue();
                if (have + qty > cap) {
                    qty = Math.max(0, cap - have);
                    note = "1/3 を超えて持つには TOB（公開買付）が要るので、そこで止めました。";
                }
                if (qty > 0 && buyer.isCompany()) {
                    try {
                        group.checkAcquisition(c, buyer.company(), co, have + qty, now);
                    } catch (CompanyException e) {
                        qty = 0;
                        note = e.getMessage();
                    }
                }
            }
            if (qty <= 0) {
                if (buyO == rest) {
                    // 相手（買い）の預かりが足りない注文は取り消して先へ進む
                    close(c, rest, "CANCELLED", now, payouts);
                    continue;
                }
                break;
            }
            execute(c, co, buyO, sellO, px, qty, now, payouts);
            filled += qty;
            value = value.add(px.multiply(BigDecimal.valueOf(qty)));
            in = order(c, orderId, true);
            if (buyO == rest || sellO == rest) {
                Order r2 = order(c, rest.id(), true);
                if (r2.remaining() == 0) {
                    close(c, r2, "FILLED", now, payouts);
                }
            }
            if (note != null) {
                break;
            }
        }
        in = order(c, orderId, true);
        if (in.remaining() == 0) {
            close(c, in, "FILLED", now, payouts);
        } else if (in.price() == null || note != null) {
            close(c, in, "CANCELLED", now, payouts);
            if (note == null && filled == 0) {
                note = "相手の注文が無かったので取り消しました。";
            }
        }
        BigDecimal avg = filled == 0 ? null : value.divide(BigDecimal.valueOf(filled), 2, RoundingMode.HALF_UP);
        return new Placed(orderId, filled, avg, note, payouts);
    }

    /** 約定1件: 株とお金を動かし、値段の記録を更新する。 */
    private void execute(Connection c, Company co, Order buyO, Order sellO, BigDecimal px, long qty, long now, List<Payout> payouts)
            throws SQLException {
        BigDecimal gross = px.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.DOWN);
        st.exec(c, "UPDATE " + orders + " SET remaining = remaining - ?, escrow = escrow - ? WHERE id = ?", qty, gross, buyO.id());
        st.exec(c, "UPDATE " + orders + " SET remaining = remaining - ? WHERE id = ?", qty, sellO.id());
        Holder buyer = Holder.parse(buyO.holder());
        long before = stocks.holding(c, co.id(), buyer);
        stocks.addShares(c, co.id(), buyer, qty);
        if (sellO.holder().startsWith(ISSUER)) {
            // 公募: 新株を発行して、代金は会社へ（手数料なし）
            st.exec(c, "UPDATE " + st.companies + " SET shares_issued = shares_issued + ?, capital = capital + ? WHERE id = ?",
                    qty, gross.divide(new BigDecimal(2), 2, RoundingMode.DOWN), co.id());
            st.moveMoney(c, st.company(c, co.id(), true), gross, now, null, LedgerKind.ISSUE, "公募 " + qty + " 株 @" + Money.format(px));
        } else {
            BigDecimal fee = gross.multiply(settings.marketFeeRate).setScale(2, RoundingMode.UP);
            stocks.pay(c, Holder.parse(sellO.holder()), gross.subtract(fee), co.id(), LedgerKind.SHARE_SALE,
                    "株の売却 " + co.display() + " " + qty + " 株 @" + Money.format(px), now, payouts);
        }
        st.exec(c, "INSERT INTO " + trades + " (company_id, at, price, qty, buyer, seller) VALUES (?, ?, ?, ?, ?, ?)",
                co.id(), now, px, qty, buyO.holder(), sellO.holder());
        String day = today(now);
        st.exec(c, "INSERT INTO " + prices + " (company_id, day, open, high, low, close, volume) VALUES (?, ?, ?, ?, ?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE high = GREATEST(high, VALUES(high)), low = LEAST(low, VALUES(low)),"
                        + " close = VALUES(close), volume = volume + VALUES(volume)", co.id(), day, px, px, px, px, qty);
        group.afterHoldingChange(c, st.company(c, co.id(), true), buyer, before, now);
    }

    /** 注文を閉じる。残っている株・預かり金を返す。 */
    private void close(Connection c, Order o, String status, long now, List<Payout> payouts) throws SQLException {
        Order cur = order(c, o.id(), true);
        if (!cur.status().equals("OPEN")) {
            return;
        }
        st.exec(c, "UPDATE " + orders + " SET status = ? WHERE id = ?", status, o.id());
        if (cur.buy()) {
            if (cur.escrow().signum() > 0) {
                stocks.pay(c, Holder.parse(cur.holder()), cur.escrow(), cur.companyId(), LedgerKind.REFUND,
                        "買い注文の残りの預かり金（#" + cur.id() + "）", now, payouts);
                st.exec(c, "UPDATE " + orders + " SET escrow = 0 WHERE id = ?", o.id());
            }
        } else if (cur.remaining() > 0 && !cur.holder().startsWith(ISSUER)) {
            stocks.addShares(c, cur.companyId(), Holder.parse(cur.holder()), cur.remaining());
        }
    }

    public List<Payout> cancel(UUID actor, boolean asCompany, long orderId, long now) throws SQLException {
        return st.db.tx(c -> {
            Order o = order(c, orderId, false);
            if (o == null) {
                throw new CompanyException("注文 #" + orderId + " はありません。");
            }
            st.company(c, o.companyId(), true);
            Holder h = stocks.actorHolder(c, actor, asCompany);
            boolean issuerOfficer = o.holder().equals(ISSUER + o.companyId())
                    && GovernanceService.isOfficer(st.company(c, o.companyId(), false), st.member(c, o.companyId(), actor));
            if (!o.holder().equals(h.key()) && !issuerOfficer) {
                throw new CompanyException("自分の注文ではありません。");
            }
            List<Payout> payouts = new ArrayList<>();
            close(c, o, "CANCELLED", now, payouts);
            return payouts;
        });
    }

    /** その日の注文を締める（日付が変わったら呼ぶ）。 */
    public List<Payout> expireDayOrders(long now) throws SQLException {
        String day = today(now);
        long startOfDay = LocalDate.parse(day).atStartOfDay(settings.zone).toInstant().toEpochMilli();
        List<Object[]> old = st.db.read(c -> st.list(c, "SELECT id, company_id FROM " + orders + " WHERE status = 'OPEN' AND created_at < ?",
                rs -> new Object[] {rs.getLong(1), rs.getLong(2)}, startOfDay));
        List<Payout> payouts = new ArrayList<>();
        for (Object[] r : old) {
            payouts.addAll(st.db.tx(c -> {
                List<Payout> out = new ArrayList<>();
                st.company(c, (Long) r[1], true);
                Order o = order(c, (Long) r[0], true);
                if (o != null && o.status().equals("OPEN")) {
                    close(c, o, "EXPIRED", now, out);
                }
                return out;
            }));
        }
        return payouts;
    }

    private void cancelAll(Connection c, Company co, long now, List<Payout> payouts, String why) throws SQLException {
        for (Order o : st.list(c, "SELECT * FROM " + orders + " WHERE company_id = ? AND status = 'OPEN' FOR UPDATE", this::mapOrder, co.id())) {
            close(c, o, "CANCELLED", now, payouts);
        }
    }

    // ------------------------------------------------------------------ 会社の注文・公募

    private String runCompanyBuy(Connection c, Company me, PendingAction p, long now, List<Payout> payouts) throws SQLException {
        String[] a = p.payload().split("\\|");
        Company target = st.company(c, Long.parseLong(a[0]), true);
        long qty = Long.parseLong(a[1]);
        if (target == null || !target.listed() || target.status() != CompanyStatus.ACTIVE) {
            return "相手の会社が上場していません";
        }
        BigDecimal limit = a[2].equals("M") ? null : new BigDecimal(a[2]);
        BigDecimal px = limit != null ? limit : upper(basePrice(c, target, now));
        if (limit != null && (limit.compareTo(upper(basePrice(c, target, now))) > 0 || limit.compareTo(lower(basePrice(c, target, now))) < 0)) {
            return "指値が今日の値幅の外です";
        }
        BigDecimal escrow = px.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.UP);
        boolean own = target.id() == me.id();
        BigDecimal room = own ? stocks.distributable(me) : me.free(settings.reserveRatio);
        if (room.compareTo(escrow) < 0) {
            return own ? "自己株式の取得に使える額（分配可能額）が足りません" : "自由に使える残高が足りません";
        }
        st.moveMoney(c, me, escrow.negate(), now, p.requestedBy(), LedgerKind.SHARE_BUY, "買い注文の預かり（" + target.display() + "）");
        long id = st.insert(c, "INSERT INTO " + orders + " (company_id, holder, side, price, qty, remaining, escrow, status, created_at)"
                + " VALUES (?, ?, 'BUY', ?, ?, ?, ?, 'OPEN', ?)", target.id(), me.asHolder().key(), limit, qty, qty, escrow, now);
        Placed r = match(c, target, id, now, payouts);
        st.noticeOfficers(c, me.id(), me.display() + " の買い注文 #" + id + ": " + r.filled() + " 株約定"
                + (r.note() == null ? "" : "（" + r.note() + "）"), now);
        return null;
    }

    /** 公募の申請（上場会社が新株を取引所で売り出す）。 */
    public long requestOffering(UUID actor, String tag, long qty, BigDecimal price, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            if (!x.officer()) {
                throw new CompanyException("社長・副社長だけが申請できます。");
            }
            if (!x.co().listed()) {
                throw new CompanyException("公募は上場している会社だけです。");
            }
            checkBand(c, x.co(), price, now);
            stocks.checkIssue(c, x.co(), qty + openIssuerQty(c, x.co().id()), price, false);
            return gov.request(c, x.co(), x.me(), PendingAction.Kind.OFFERING, qty + "|" + price.toPlainString(),
                    "公募（新株 " + qty + " 株を 1株 " + Money.format(price) + " で売り出し）", now);
        });
    }

    private long openIssuerQty(Connection c, long companyId) throws SQLException {
        Long n = st.one(c, "SELECT COALESCE(SUM(remaining), 0) FROM " + orders + " WHERE company_id = ? AND holder = ? AND status = 'OPEN'",
                rs -> rs.getLong(1), companyId, ISSUER + companyId);
        return n == null ? 0 : n;
    }

    private String runOffering(Connection c, Company co, PendingAction p, long now, List<Payout> payouts) throws SQLException {
        String[] a = p.payload().split("\\|");
        long qty = Long.parseLong(a[0]);
        BigDecimal price = new BigDecimal(a[1]);
        try {
            if (!co.listed()) {
                return "上場していません";
            }
            checkBand(c, co, price, now);
            stocks.checkIssue(c, co, qty + openIssuerQty(c, co.id()), price, false);
        } catch (CompanyException e) {
            return e.getMessage();
        }
        long id = st.insert(c, "INSERT INTO " + orders + " (company_id, holder, side, price, qty, remaining, escrow, status, created_at)"
                + " VALUES (?, ?, 'SELL', ?, ?, ?, 0, 'OPEN', ?)", co.id(), ISSUER + co.id(), price, qty, qty, now);
        match(c, co, id, now, payouts);
        st.news(c, co.id(), "OFFERING", co.display() + " が公募を始めました（新株 " + qty + " 株、1株 " + Money.format(price) + "、本日限り）。", now);
        return null;
    }

    // ------------------------------------------------------------------ 上場

    public String applyListing(UUID actor, String tag, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            Company co = x.co();
            if (!x.officer()) {
                throw new CompanyException("社長・副社長だけが申請できます。");
            }
            StockService.requireCorp(co);
            if (co.listed()) {
                throw new CompanyException("すでに上場しています。");
            }
            int members = st.countMembers(c, co.id());
            if (co.level() < settings.listingMinLevel || members < settings.listingMinMembers) {
                throw new CompanyException("上場の条件: 会社レベル " + settings.listingMinLevel + " 以上・社員 " + settings.listingMinMembers
                        + " 人以上（子会社の社員は数えない）。いま Lv" + co.level() + "・" + members + " 人。");
            }
            st.exec(c, "UPDATE " + st.companies + " SET listing_requested_at = ? WHERE id = ?", now, co.id());
            Integer alts = st.one(c, "SELECT COUNT(*) FROM (SELECT p.ip_hash FROM " + st.members + " m JOIN " + st.players
                    + " p ON p.uuid = m.uuid WHERE m.company_id = ? AND p.ip_hash IS NOT NULL GROUP BY p.ip_hash HAVING COUNT(*) > 1) g",
                    rs -> rs.getInt(1), co.id());
            st.adminLog(c, actor, co.id(), null, "LISTING_APPLY", "上場申請（Lv" + co.level() + "・社員 " + members + " 人"
                    + (alts != null && alts > 0 ? "・同じ IP の社員 " + alts + " 組 → /companyadmin alts " + co.tag() : "") + "）", now);
            return "上場を申請しました。運営が審査します。";
        });
    }

    /** 運営の審査。base は上場時の基準値（null なら1株の純資産）。 */
    public String decideListing(UUID admin, String tag, boolean approve, BigDecimal base, String reason, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = st.company(c, stocks.byTag(c, tag).id(), true);
            if (co.listed()) {
                throw new CompanyException("すでに上場しています。");
            }
            st.exec(c, "UPDATE " + st.companies + " SET listing_requested_at = NULL WHERE id = ?", co.id());
            if (!approve) {
                st.adminLog(c, admin, co.id(), null, "LISTING_REJECT", reason, now);
                st.noticeOfficers(c, co.id(), co.display() + " の上場申請は通りませんでした。" + (reason == null ? "" : "理由: " + reason), now);
                return co.display() + " の上場申請を却下しました。";
            }
            StockService.requireCorp(co);
            BigDecimal b = base != null ? base : stocks.bookValue(c, co).max(BigDecimal.ONE);
            st.exec(c, "UPDATE " + st.companies + " SET listed = 1, listed_at = ?, base_price = ?, delist_warn_since = NULL WHERE id = ?",
                    now, b, co.id());
            // 上場したら譲渡制限は外れる。出ている相対取引は返す
            st.adminLog(c, admin, co.id(), null, "LISTING_APPROVE", "基準値 " + b.toPlainString(), now);
            st.news(c, co.id(), "LISTING", "【上場】" + co.display() + " が上場しました（基準値 " + Money.format(b) + "）。/company market " + co.tag(), now);
            st.noticeAll(c, co.id(), co.display() + " が上場しました。株は取引所（/company market）で自由に売買できます。", now);
            return co.display() + " を上場させました。";
        });
    }

    public List<Payout> delist(UUID admin, String tag, String reason, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = st.company(c, stocks.byTag(c, tag).id(), true);
            return delistLocked(c, co, admin, reason, now);
        });
    }

    private List<Payout> delistLocked(Connection c, Company co, UUID admin, String reason, long now) throws SQLException {
        List<Payout> payouts = new ArrayList<>();
        if (!co.listed()) {
            throw new CompanyException(co.display() + " は上場していません。");
        }
        cancelAll(c, co, now, payouts, "上場廃止");
        for (Long tob : st.list(c, "SELECT id FROM " + tobs + " WHERE company_id = ? AND status = 'OPEN'", rs -> rs.getLong(1), co.id())) {
            cancelTob(c, tob, now, payouts, "上場廃止");
        }
        st.exec(c, "UPDATE " + st.companies + " SET listed = 0, delist_warn_since = NULL WHERE id = ?", co.id());
        st.adminLog(c, admin, co.id(), null, "DELIST", reason, now);
        st.news(c, co.id(), "DELIST", "【上場廃止】" + co.display() + "（" + reason + "）。株は相対取引（譲渡には会社の承認）に戻ります。", now);
        return payouts;
    }

    /** 上場の条件を割り込んだまま猶予を過ぎた会社を上場廃止にする（定期処理）。 */
    public List<Payout> checkListings(long now) throws SQLException {
        List<Payout> payouts = new ArrayList<>();
        List<Long> ids = st.db.read(c -> st.list(c, "SELECT id FROM " + st.companies + " WHERE listed = 1 AND status <> 'DISSOLVED'",
                rs -> rs.getLong(1)));
        for (long id : ids) {
            payouts.addAll(st.db.tx(c -> {
                Company co = st.company(c, id, true);
                if (co == null || !co.listed()) {
                    return List.of();
                }
                boolean ok = co.status() == CompanyStatus.ACTIVE && co.level() >= settings.listingMinLevel
                        && st.countMembers(c, id) >= settings.listingMinMembers;
                Long since = st.one(c, "SELECT delist_warn_since FROM " + st.companies + " WHERE id = ?", rs -> {
                    long v = rs.getLong(1);
                    return rs.wasNull() ? null : v;
                }, id);
                if (ok) {
                    if (since != null) {
                        st.exec(c, "UPDATE " + st.companies + " SET delist_warn_since = NULL WHERE id = ?", id);
                    }
                    return List.of();
                }
                if (since == null) {
                    st.exec(c, "UPDATE " + st.companies + " SET delist_warn_since = ? WHERE id = ?", now, id);
                    st.noticeOfficers(c, id, co.display() + " は上場の条件を割り込みました。" + (settings.delistGraceMillis / Settings.DAY)
                            + " 日以内に戻らないと上場廃止になります。", now);
                    return List.of();
                }
                if (since + settings.delistGraceMillis <= now) {
                    return delistLocked(c, co, null, "上場の条件を割り込んだまま " + (settings.delistGraceMillis / Settings.DAY) + " 日", now);
                }
                return List.of();
            }));
        }
        return payouts;
    }

    // ------------------------------------------------------------------ TOB（公開買付）

    /** プレイヤーの TOB。代金（price × max）は払い済み。 */
    public long launchTob(UUID actor, boolean asCompany, String tag, BigDecimal price, long max, int days, BigDecimal paid, long now)
            throws SQLException {
        if (days < 1 || days > 14) {
            throw new CompanyException("期間は 1〜14 日です。");
        }
        return st.db.tx(c -> {
            Company co = st.company(c, listedByTag(c, tag).id(), true);
            Holder h = stocks.actorHolder(c, actor, asCompany);
            if (h.isCompany() && h.company() == co.id()) {
                throw new CompanyException("自社への TOB はできません（自己株式の取得は買い注文で）。");
            }
            if (h.isCompany()) {
                Company me = st.company(c, h.company(), true);
                long id = gov.request(c, me, st.member(c, me.id(), actor), PendingAction.Kind.TOB_LAUNCH,
                        co.id() + "|" + price.toPlainString() + "|" + max + "|" + days,
                        co.display() + " への公開買付（1株 " + Money.format(price) + "、最大 " + max + " 株、" + days + " 日間）", now);
                return -id;
            }
            BigDecimal need = price.multiply(BigDecimal.valueOf(max)).setScale(2, RoundingMode.UP);
            if (paid.compareTo(need) != 0) {
                throw new CompanyException("預かり金が合いません。");
            }
            return insertTob(c, co, h, price, max, days, need, now);
        });
    }

    private long insertTob(Connection c, Company co, Holder buyer, BigDecimal price, long max, int days, BigDecimal escrow, long now)
            throws SQLException {
        long id = st.insert(c, "INSERT INTO " + tobs + " (company_id, buyer, price, max_shares, escrow, start_at, end_at, status)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN')", co.id(), buyer.key(), price, max, escrow, now, now + days * Settings.DAY);
        st.news(c, co.id(), "TOB", "【公開買付】" + stocks.holderName(c, buyer) + " が " + co.display() + " の株を 1株 "
                + Money.format(price) + " で最大 " + max + " 株買い付けます（" + days + " 日間・#" + id + "）。応募: /company tob tender " + id + " <株数>", now);
        return id;
    }

    private String runCompanyTob(Connection c, Company me, PendingAction p, long now, List<Payout> payouts) throws SQLException {
        String[] a = p.payload().split("\\|");
        Company co = st.company(c, Long.parseLong(a[0]), true);
        BigDecimal price = new BigDecimal(a[1]);
        long max = Long.parseLong(a[2]);
        int days = Integer.parseInt(a[3]);
        if (co == null || !co.listed()) {
            return "相手が上場していません";
        }
        BigDecimal need = price.multiply(BigDecimal.valueOf(max)).setScale(2, RoundingMode.UP);
        if (me.free(settings.reserveRatio).compareTo(need) < 0) {
            return "自由に使える残高が足りません";
        }
        st.moveMoney(c, me, need.negate(), now, p.requestedBy(), LedgerKind.TOB, "公開買付の預かり（" + co.display() + "）");
        insertTob(c, co, me.asHolder(), price, max, days, need, now);
        return null;
    }

    public String tender(UUID actor, boolean asCompany, long tobId, long amount, long now) throws SQLException {
        return st.db.tx(c -> {
            Object[] t = tob(c, tobId);
            if (t == null || !"OPEN".equals(t[5]) || (Long) t[4] <= now) {
                throw new CompanyException("応募できる TOB ではありません。");
            }
            long companyId = (Long) t[0];
            st.company(c, companyId, true);
            Holder h = stocks.actorHolder(c, actor, asCompany);
            if (h.key().equals(t[1])) {
                throw new CompanyException("自分の TOB には応募できません。");
            }
            stocks.addShares(c, companyId, h, -amount);
            st.exec(c, "INSERT INTO " + tenders + " (tob_id, holder, amount) VALUES (?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE amount = amount + VALUES(amount)", tobId, h.key(), amount);
            return "TOB #" + tobId + " に " + amount + " 株応募しました（期限まで取り下げられます）。";
        });
    }

    public String withdrawTender(UUID actor, boolean asCompany, long tobId, long now) throws SQLException {
        return st.db.tx(c -> {
            Object[] t = tob(c, tobId);
            if (t == null || !"OPEN".equals(t[5])) {
                throw new CompanyException("取り下げられる TOB ではありません。");
            }
            st.company(c, (Long) t[0], true);
            Holder h = stocks.actorHolder(c, actor, asCompany);
            Long n = st.one(c, "SELECT amount FROM " + tenders + " WHERE tob_id = ? AND holder = ? FOR UPDATE", rs -> rs.getLong(1), tobId, h.key());
            if (n == null) {
                throw new CompanyException("応募していません。");
            }
            st.exec(c, "DELETE FROM " + tenders + " WHERE tob_id = ? AND holder = ?", tobId, h.key());
            stocks.addShares(c, (Long) t[0], h, n);
            return "TOB #" + tobId + " への応募 " + n + " 株を取り下げました。";
        });
    }

    /** [company_id, buyer, price, max, end_at, status, escrow] */
    private Object[] tob(Connection c, long id) throws SQLException {
        return st.one(c, "SELECT company_id, buyer, price, max_shares, end_at, status, escrow FROM " + tobs + " WHERE id = ? FOR UPDATE",
                rs -> new Object[] {rs.getLong(1), rs.getString(2), rs.getBigDecimal(3), rs.getLong(4), rs.getLong(5),
                        rs.getString(6), rs.getBigDecimal(7)}, id);
    }

    /** 期限が来た TOB を決済する。応募が上限を超えたら按分。 */
    public List<Payout> settleTobs(long now) throws SQLException {
        List<Payout> payouts = new ArrayList<>();
        List<Long> due = st.db.read(c -> st.list(c, "SELECT id FROM " + tobs + " WHERE status = 'OPEN' AND end_at <= ?", rs -> rs.getLong(1), now));
        for (long id : due) {
            payouts.addAll(st.db.tx(c -> {
                List<Payout> out = new ArrayList<>();
                Object[] t = tob(c, id);
                if (t == null || !"OPEN".equals(t[5]) || (Long) t[4] > now) {
                    return out;
                }
                Company co = st.company(c, (Long) t[0], true);
                Holder buyer = Holder.parse((String) t[1]);
                BigDecimal price = (BigDecimal) t[2];
                long max = (Long) t[3];
                List<Object[]> ts = st.list(c, "SELECT holder, amount FROM " + tenders + " WHERE tob_id = ? FOR UPDATE",
                        rs -> new Object[] {rs.getString(1), rs.getLong(2)}, id);
                long total = ts.stream().mapToLong(r -> (Long) r[1]).sum();
                long take = Math.min(total, max);
                if (buyer.isCompany() && take > 0) {
                    try {
                        group.checkAcquisition(c, buyer.company(), co, stocks.holding(c, co.id(), buyer) + take, now);
                    } catch (CompanyException e) {
                        cancelTob(c, id, now, out, e.getMessage());
                        return out;
                    }
                }
                long before = stocks.holding(c, co.id(), buyer);
                long bought = 0;
                for (Object[] r : ts) {
                    Holder h = Holder.parse((String) r[0]);
                    long amt = (Long) r[1];
                    long accept = total <= max ? amt : amt * max / total;
                    if (accept > 0) {
                        stocks.pay(c, h, price.multiply(BigDecimal.valueOf(accept)).setScale(2, RoundingMode.DOWN), co.id(),
                                LedgerKind.SHARE_SALE, "TOB #" + id + " への売却 " + accept + " 株", now, out);
                        bought += accept;
                    }
                    if (amt - accept > 0) {
                        stocks.addShares(c, co.id(), h, amt - accept);
                    }
                    stocks.notifyHolder(c, h, co.id(), "TOB #" + id + "（" + co.display() + "）: 応募 " + amt + " 株のうち " + accept
                            + " 株が買い取られました。", now);
                }
                stocks.addShares(c, co.id(), buyer, bought);
                BigDecimal spent = price.multiply(BigDecimal.valueOf(bought)).setScale(2, RoundingMode.DOWN);
                BigDecimal left = ((BigDecimal) t[6]).subtract(spent);
                stocks.pay(c, buyer, left, co.id(), LedgerKind.REFUND, "TOB #" + id + " の預かり金の残り", now, out);
                st.exec(c, "DELETE FROM " + tenders + " WHERE tob_id = ?", id);
                st.exec(c, "UPDATE " + tobs + " SET status = 'DONE' WHERE id = ?", id);
                st.news(c, co.id(), "TOB", "【公開買付の結果】#" + id + " " + stocks.holderName(c, buyer) + " は " + co.display() + " の株を "
                        + bought + " 株買い付けました（応募 " + total + " 株）。", now);
                group.afterHoldingChange(c, st.company(c, co.id(), true), buyer, before, now);
                return out;
            }));
        }
        return payouts;
    }

    private void cancelTob(Connection c, long id, long now, List<Payout> payouts, String why) throws SQLException {
        Object[] t = tob(c, id);
        if (t == null || !"OPEN".equals(t[5])) {
            return;
        }
        for (Object[] r : st.list(c, "SELECT holder, amount FROM " + tenders + " WHERE tob_id = ?",
                rs -> new Object[] {rs.getString(1), rs.getLong(2)}, id)) {
            stocks.addShares(c, (Long) t[0], Holder.parse((String) r[0]), (Long) r[1]);
        }
        st.exec(c, "DELETE FROM " + tenders + " WHERE tob_id = ?", id);
        stocks.pay(c, Holder.parse((String) t[1]), (BigDecimal) t[6], (Long) t[0], LedgerKind.REFUND, "TOB #" + id + " の取り消し", now, payouts);
        st.exec(c, "UPDATE " + tobs + " SET status = 'CANCELLED' WHERE id = ?", id);
        st.news(c, (Long) t[0], "TOB", "TOB #" + id + " は取り消されました（" + why + "）。", now);
    }

    /** 解散する会社の片づけ: その会社の株の注文・TOB と、その会社が出している注文・TOB を返す。 */
    private void onLiquidate(Connection c, Company co, long now, List<Payout> payouts) throws SQLException {
        cancelAll(c, co, now, payouts, "解散");
        for (Long id : st.list(c, "SELECT id FROM " + tobs + " WHERE (company_id = ? OR buyer = ?) AND status = 'OPEN'",
                rs -> rs.getLong(1), co.id(), co.asHolder().key())) {
            cancelTob(c, id, now, payouts, "解散");
        }
        for (Order o : st.list(c, "SELECT * FROM " + orders + " WHERE holder = ? AND status = 'OPEN' FOR UPDATE", this::mapOrder,
                co.asHolder().key())) {
            close(c, o, "CANCELLED", now, payouts);
        }
        // その会社が応募している TOB の株は、発行会社の自己株式に戻る（持ち株の処理と同じ）
        for (Object[] r : st.list(c, "SELECT t.tob_id, t.amount, b.company_id FROM " + tenders + " t JOIN " + tobs + " b ON b.id = t.tob_id"
                + " WHERE t.holder = ? AND b.status = 'OPEN'", rs -> new Object[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)}, co.asHolder().key())) {
            st.exec(c, "DELETE FROM " + tenders + " WHERE tob_id = ? AND holder = ?", r[0], co.asHolder().key());
            stocks.addShares(c, (Long) r[2], Holder.company((Long) r[2]), (Long) r[1]);
        }
    }

    // ------------------------------------------------------------------ 表示

    public List<String> board(UUID viewer, String tag, long now) throws SQLException {
        return st.db.read(c -> {
            List<String> out = new ArrayList<>();
            if (tag == null) {
                out.add("取引所（上場している会社）");
                for (Company co : st.list(c, "SELECT * FROM " + st.companies + " WHERE listed = 1 AND status <> 'DISSOLVED' ORDER BY id",
                        st::company)) {
                    BigDecimal last = stocks.lastPrice(c, co.id());
                    BigDecimal base = basePrice(c, co, now);
                    String chg = last == null ? "" : " §7(" + pctChange(base, last) + ")";
                    out.add("§f" + co.display() + " §7" + co.industry().label() + " §f" + (last == null ? "取引なし" : Money.format(last)) + chg
                            + " §8/company market " + co.tag());
                }
                if (out.size() == 1) {
                    out.add("§7まだありません。");
                }
                return out;
            }
            Company co = listedByTag(c, tag);
            BigDecimal base = basePrice(c, co, now);
            BigDecimal last = stocks.lastPrice(c, co.id());
            out.add(co.display() + " の板 §7(値幅 " + Money.format(lower(base)) + "〜" + Money.format(upper(base)) + ")");
            Object[] today = st.one(c, "SELECT open, high, low, close, volume FROM " + prices + " WHERE company_id = ? AND day = ?",
                    rs -> new Object[] {rs.getBigDecimal(1), rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getLong(5)},
                    co.id(), today(now));
            out.add("§7前日終値 §f" + Money.format(base) + " §7現在値 §f" + (last == null ? "-" : Money.format(last))
                    + (last == null ? "" : " §7(" + pctChange(base, last) + ")"));
            if (today != null) {
                out.add("§7今日 始値 " + Money.format((BigDecimal) today[0]) + " 高値 " + Money.format((BigDecimal) today[1])
                        + " 安値 " + Money.format((BigDecimal) today[2]) + " 終値 " + Money.format((BigDecimal) today[3]) + " 出来高 " + today[4]);
            }
            List<Object[]> asks = st.list(c, "SELECT price, SUM(remaining) FROM " + orders + " WHERE company_id = ? AND side = 'SELL'"
                    + " AND status = 'OPEN' GROUP BY price ORDER BY price ASC LIMIT 5", rs -> new Object[] {rs.getBigDecimal(1), rs.getLong(2)}, co.id());
            for (int i = asks.size() - 1; i >= 0; i--) {
                out.add("   §c売 " + Money.format((BigDecimal) asks.get(i)[0]) + " §7× " + asks.get(i)[1]);
            }
            out.add("   §8──────");
            for (Object[] b : st.list(c, "SELECT price, SUM(remaining) FROM " + orders + " WHERE company_id = ? AND side = 'BUY'"
                    + " AND status = 'OPEN' AND price IS NOT NULL GROUP BY price ORDER BY price DESC LIMIT 5",
                    rs -> new Object[] {rs.getBigDecimal(1), rs.getLong(2)}, co.id())) {
                out.add("   §a買 " + Money.format((BigDecimal) b[0]) + " §7× " + b[1]);
            }
            List<BigDecimal> closes = st.list(c, "SELECT close FROM " + prices + " WHERE company_id = ? ORDER BY day DESC LIMIT 14",
                    rs -> rs.getBigDecimal(1), co.id());
            if (closes.size() > 1) {
                out.add("§7終値の推移（14日）: §f" + spark(closes));
            }
            out.add("§8買う: /company market buy " + co.tag() + " <株数> <値段|market>  売る: sell  注文: /company market orders");
            return out;
        });
    }

    private static String pctChange(BigDecimal base, BigDecimal last) {
        if (base.signum() == 0) {
            return "-";
        }
        BigDecimal p = last.subtract(base).multiply(new BigDecimal(100)).divide(base, 2, RoundingMode.HALF_UP);
        return (p.signum() >= 0 ? "§a+" : "§c") + p.toPlainString() + "%§7";
    }

    private static String spark(List<BigDecimal> newestFirst) {
        String bars = "▁▂▃▄▅▆▇█";
        List<BigDecimal> v = new ArrayList<>(newestFirst);
        java.util.Collections.reverse(v);
        BigDecimal min = v.stream().min(BigDecimal::compareTo).orElse(BigDecimal.ZERO);
        BigDecimal max = v.stream().max(BigDecimal::compareTo).orElse(BigDecimal.ONE);
        BigDecimal span = max.subtract(min);
        StringBuilder sb = new StringBuilder();
        for (BigDecimal x : v) {
            int i = span.signum() == 0 ? 3 : x.subtract(min).multiply(new BigDecimal(7)).divide(span, 0, RoundingMode.HALF_UP).intValue();
            sb.append(bars.charAt(Math.max(0, Math.min(7, i))));
        }
        return sb.toString() + " §7(" + Money.format(min) + "〜" + Money.format(max) + ")";
    }

    public List<String> myOrders(UUID actor, boolean asCompany) throws SQLException {
        return st.db.read(c -> {
            Holder h = stocks.actorHolder(c, actor, asCompany);
            List<String> out = new ArrayList<>();
            out.add("出している注文（今日限り）");
            for (Order o : st.list(c, "SELECT * FROM " + orders + " WHERE holder = ? AND status = 'OPEN' ORDER BY id", this::mapOrder, h.key())) {
                Company co = st.company(c, o.companyId(), false);
                out.add("§e#" + o.id() + " §f" + co.display() + " " + (o.buy() ? "§a買" : "§c売") + " §f" + o.remaining() + "/" + o.qty()
                        + " 株 @" + (o.price() == null ? "成行" : Money.format(o.price())) + " §8取消: /company market cancel " + o.id());
            }
            for (Object[] r : st.list(c, "SELECT t.tob_id, t.amount, b.company_id, b.price, b.end_at FROM " + tenders + " t JOIN " + tobs
                    + " b ON b.id = t.tob_id WHERE t.holder = ? AND b.status = 'OPEN'", rs -> new Object[] {rs.getLong(1), rs.getLong(2),
                    rs.getLong(3), rs.getBigDecimal(4), rs.getLong(5)}, h.key())) {
                out.add("§6TOB #" + r[0] + " に " + r[1] + " 株応募中（1株 " + Money.format((BigDecimal) r[3]) + "、"
                        + Views.time((Long) r[4], settings.zone) + " まで）");
            }
            if (out.size() == 1) {
                out.add("§7ありません。");
            }
            return out;
        });
    }

    public List<String> tobList(long now) throws SQLException {
        return st.db.read(c -> {
            List<String> out = new ArrayList<>();
            out.add("公開買付（TOB）");
            for (Object[] r : st.list(c, "SELECT id, company_id, buyer, price, max_shares, end_at FROM " + tobs + " WHERE status = 'OPEN' ORDER BY id",
                    rs -> new Object[] {rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getBigDecimal(4), rs.getLong(5), rs.getLong(6)})) {
                Company co = st.company(c, (Long) r[1], false);
                Long tendered = st.one(c, "SELECT COALESCE(SUM(amount), 0) FROM " + tenders + " WHERE tob_id = ?", rs -> rs.getLong(1), r[0]);
                out.add("§e#" + r[0] + " §f" + stocks.holderName(c, Holder.parse((String) r[2])) + " → " + co.display() + " 1株 "
                        + Money.format((BigDecimal) r[3]) + " 最大 " + r[4] + " 株 §7応募 " + tendered + " 株・" + Views.time((Long) r[5], settings.zone) + " まで");
            }
            if (out.size() == 1) {
                out.add("§7ありません。");
            }
            return out;
        });
    }

    // ------------------------------------------------------------------ 決算

    private static final List<LedgerKind> INCOME = List.of(LedgerKind.SALE, LedgerKind.DIVIDEND_IN, LedgerKind.SHARE_SALE,
            LedgerKind.LOAN_REPAY_IN, LedgerKind.REQUEST_REWARD, LedgerKind.GROUP_IN);
    private static final List<LedgerKind> EXPENSE = List.of(LedgerKind.SALARY, LedgerKind.BONUS, LedgerKind.BUYBACK, LedgerKind.FEE,
            LedgerKind.LEVELUP, LedgerKind.TYPE_CHANGE, LedgerKind.INDUSTRY_CHANGE, LedgerKind.FINE, LedgerKind.REQUEST_PAY,
            LedgerKind.SUBSIDIARY, LedgerKind.GROUP_OUT, LedgerKind.SHARE_BUY, LedgerKind.TOB, LedgerKind.LOAN_REPAY_OUT);

    /** 決算を作る（定期処理）。台帳から自動で集計するので、手で書き換えられない。 */
    public List<Payout> makeReports(long now) throws SQLException {
        List<Long> due = st.db.read(c -> st.list(c, "SELECT id FROM " + st.companies + " WHERE status <> 'DISSOLVED'"
                + " AND (next_report_at IS NULL OR next_report_at <= ?)", rs -> rs.getLong(1), now));
        for (long id : due) {
            st.db.tx(c -> {
                Company co = st.company(c, id, true);
                Long next = st.one(c, "SELECT next_report_at FROM " + st.companies + " WHERE id = ?", rs -> {
                    long v = rs.getLong(1);
                    return rs.wasNull() ? null : v;
                }, id);
                if (co == null || co.dissolved()) {
                    return null;
                }
                if (next == null) {
                    st.exec(c, "UPDATE " + st.companies + " SET next_report_at = ? WHERE id = ?", co.createdAt() + settings.reportIntervalMillis, id);
                    return null;
                }
                if (next > now) {
                    return null;
                }
                long start = next - settings.reportIntervalMillis;
                BigDecimal income = sum(c, id, INCOME, start, next);
                BigDecimal expense = sum(c, id, EXPENSE, start, next).negate();
                BigDecimal div = sum(c, id, List.of(LedgerKind.DIVIDEND_OUT), start, next).negate();
                int members = st.countMembers(c, id);
                st.exec(c, "INSERT IGNORE INTO " + reports + " (company_id, period_end, income, expense, net, balance, dividends, members)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)", id, next, income, expense, income.subtract(expense), co.balance(), div, members);
                st.exec(c, "UPDATE " + st.companies + " SET next_report_at = ? WHERE id = ?", next + settings.reportIntervalMillis, id);
                if (co.listed()) {
                    st.news(c, id, "REPORT", "【決算】" + co.display() + " 収入 " + Money.format(income) + " / 支出 " + Money.format(expense)
                            + " / 純利益 " + Money.format(income.subtract(expense)) + " / 残高 " + Money.format(co.balance()), now);
                }
                return null;
            });
        }
        checkRetailDominance(now);
        return List.of();
    }

    private BigDecimal sum(Connection c, long id, List<LedgerKind> kinds, long from, long to) throws SQLException {
        StringBuilder in = new StringBuilder();
        Object[] args = new Object[kinds.size() + 3];
        args[0] = id;
        args[1] = from;
        args[2] = to;
        for (int i = 0; i < kinds.size(); i++) {
            in.append(i == 0 ? "?" : ", ?");
            args[i + 3] = kinds.get(i).name();
        }
        BigDecimal v = st.one(c, "SELECT COALESCE(SUM(amount), 0) FROM " + st.ledger + " WHERE company_id = ? AND at >= ? AND at < ?"
                + " AND kind IN (" + in + ")", rs -> rs.getBigDecimal(1), args);
        return v == null ? BigDecimal.ZERO : v;
    }

    public List<String> reportLines(UUID viewer, String tag) throws SQLException {
        return st.db.read(c -> {
            Company co = tag == null ? companies.ctx(c, viewer, null, false).co() : stocks.byTag(c, tag);
            boolean inside = st.member(c, co.id(), viewer) != null || group.isAncestorOfficer(c, viewer, co);
            if (!co.listed() && !inside) {
                throw new CompanyException("非上場の会社の決算は、社員と親会社の役員だけが見られます。");
            }
            List<String> out = new ArrayList<>();
            out.add(co.display() + " の決算（" + (settings.reportIntervalMillis / Settings.DAY) + " 日ごと・台帳から自動で集計）");
            for (Object[] r : st.list(c, "SELECT period_end, income, expense, net, balance, dividends, members FROM " + reports
                            + " WHERE company_id = ? ORDER BY period_end DESC LIMIT 4",
                    rs -> new Object[] {rs.getLong(1), rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getBigDecimal(5),
                            rs.getBigDecimal(6), rs.getInt(7)}, co.id())) {
                BigDecimal net = (BigDecimal) r[3];
                out.add("§7" + Views.time((Long) r[0], settings.zone) + " まで §f収入 " + Money.format((BigDecimal) r[1]) + " 支出 "
                        + Money.format((BigDecimal) r[2]) + " " + (net.signum() >= 0 ? "§a" : "§c") + "純利益 " + Money.format(net)
                        + " §7残高 " + Money.format((BigDecimal) r[4]) + " 配当 " + Money.format((BigDecimal) r[5]) + " 社員 " + r[6]);
            }
            if (out.size() == 1) {
                out.add("§7まだありません（設立から " + (settings.reportIntervalMillis / Settings.DAY) + " 日ごとに作られます）。");
            }
            out.add("§8収入: 売上・配当・株の売却・返済の受け取り・グループからの入金");
            out.add("§8支出: 給与・賞与・買い取り・維持費・昇格費・変更費・課徴金・子会社・グループへの送金・株の購入・返済");
            return out;
        });
    }

    /** 独占禁止法の監視: 小売の売上の 50% 超を1グループが占めたら運営に届く（週1回）。 */
    private void checkRetailDominance(long now) throws SQLException {
        st.db.tx(c -> {
            Long last = st.one(c, "SELECT MAX(at) FROM " + st.adminLog + " WHERE action = 'RETAIL_CHECK'", rs -> {
                long v = rs.getLong(1);
                return rs.wasNull() ? null : v;
            });
            if (last != null && last + 7 * Settings.DAY > now) {
                return null;
            }
            st.adminLog(c, null, null, null, "RETAIL_CHECK", null, now);
            String from = today(now - 7 * Settings.DAY);
            List<Object[]> rows = st.list(c, "SELECT company_id, SUM(amount) FROM " + st.prefix + "sales WHERE day >= ? GROUP BY company_id",
                    rs -> new Object[] {rs.getLong(1), rs.getBigDecimal(2)}, from);
            BigDecimal total = BigDecimal.ZERO;
            Map<Long, BigDecimal> byRoot = new HashMap<>();
            for (Object[] r : rows) {
                Company co = st.company(c, (Long) r[0], false);
                if (co == null) {
                    continue;
                }
                Company root = co;
                int guard = 0;
                for (Company p = group.parentOf(c, root); p != null && guard++ < 10; p = group.parentOf(c, p)) {
                    root = p;
                }
                byRoot.merge(root.id(), (BigDecimal) r[1], BigDecimal::add);
                total = total.add((BigDecimal) r[1]);
            }
            if (total.signum() <= 0) {
                return null;
            }
            for (Map.Entry<Long, BigDecimal> e : byRoot.entrySet()) {
                BigDecimal share = e.getValue().divide(total, 4, RoundingMode.DOWN);
                if (share.compareTo(new BigDecimal("0.5")) > 0) {
                    Company root = st.company(c, e.getKey(), false);
                    st.adminLog(c, null, root.id(), null, "RETAIL_DOMINANCE", root.display() + " グループが小売の売上の "
                            + share.multiply(new BigDecimal(100)).setScale(1, RoundingMode.DOWN) + "% を占めています（直近7日）", now);
                }
            }
            return null;
        });
    }

    // ------------------------------------------------------------------ 補助

    Company listedByTag(Connection c, String tag) throws SQLException {
        Company co = stocks.byTag(c, tag);
        if (!co.listed()) {
            throw new CompanyException(co.display() + " は上場していません（非上場の株は /company stock sell で相対取引）。");
        }
        return co;
    }

    private Order order(Connection c, long id, boolean lock) throws SQLException {
        return st.one(c, "SELECT * FROM " + orders + " WHERE id = ?" + (lock ? " FOR UPDATE" : ""), this::mapOrder, id);
    }

    private Order mapOrder(java.sql.ResultSet rs) throws SQLException {
        return new Order(rs.getLong("id"), rs.getLong("company_id"), rs.getString("holder"), rs.getString("side"),
                rs.getBigDecimal("price"), rs.getLong("qty"), rs.getLong("remaining"), rs.getBigDecimal("escrow"),
                rs.getString("status"), rs.getLong("created_at"));
    }

    /** 運営の売却命令: 持ち主の株を、今日の値幅の下限で売りに出す（買いがあれば約定、残りは日付が変わると戻る）。 */
    public Placed forceSell(UUID admin, String tag, String holderSpec, long qty, String reason, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = st.company(c, listedByTag(c, tag).id(), true);
            Holder h = stocks.parseHolder(c, holderSpec);
            stocks.addShares(c, co.id(), h, -qty);
            BigDecimal px = lower(basePrice(c, co, now));
            long id = st.insert(c, "INSERT INTO " + orders + " (company_id, holder, side, price, qty, remaining, escrow, status, created_at)"
                    + " VALUES (?, ?, 'SELL', ?, ?, ?, 0, 'OPEN', ?)", co.id(), h.key(), px, qty, qty, now);
            st.adminLog(c, admin, co.id(), h.isPlayer() ? h.player() : null, "FORCE_SELL", h.key() + " " + qty + " 株: " + reason, now);
            st.news(c, co.id(), "FORCE_SELL", "【処分】" + stocks.holderName(c, h) + " が持つ " + co.display() + " の株 " + qty
                    + " 株に売却命令を出し、取引所で売りに出しました。理由: " + reason, now);
            return match(c, co, id, now, new ArrayList<>());
        });
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
