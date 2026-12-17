package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyStatus;
import net.domcraft.domcompany.model.CompanyType;
import net.domcraft.domcompany.model.Holder;
import net.domcraft.domcompany.model.Industry;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.model.Rank;
import net.domcraft.domcompany.service.CompanyService.Ctx;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 親会社・子会社。関係は持ち株比率から自動で決まる（申請は要らない）。
 *
 * <ul>
 *   <li>50% 超: 子会社（2/3 以上で特別決議も単独で通せる）、100%: 完全子会社</li>
 *   <li>20% 以上: 関連会社（表示だけ）</li>
 *   <li>子会社は親会社（とその上）の株を持てない・持ち合いは各 25% まで・階層は孫まで・子会社の数はレベルで決まる</li>
 *   <li>同じ業種の会社の子会社化は運営へ自動で届け出る（企業結合の届出）</li>
 * </ul>
 */
public final class GroupService {

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final GovernanceService gov;
    private final StockService stocks;

    public GroupService(Settings settings, CompanyStorage st, CompanyService companies, GovernanceService gov, StockService stocks) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.gov = gov;
        this.stocks = stocks;
        stocks.setGroup(this);
        gov.register(PendingAction.Kind.SUBSIDIARY_CREATE, this::runCreate);
        gov.register(PendingAction.Kind.GROUP_TRANSFER, this::runTransfer);
    }

    // ------------------------------------------------------------------ 関係

    /** 持ち株比率（社外に出ている株に対する割合）。 */
    public BigDecimal ratio(Connection c, Company target, Holder h) throws SQLException {
        long out = stocks.outstanding(c, target);
        if (out <= 0) {
            return BigDecimal.ZERO;
        }
        return BigDecimal.valueOf(stocks.holding(c, target.id(), h)).divide(BigDecimal.valueOf(out), 4, RoundingMode.DOWN);
    }

    /** 親会社（50% 超を持つ会社）。無ければ null。 */
    public Company parentOf(Connection c, Company co) throws SQLException {
        if (!co.isCorporation()) {
            return null;
        }
        long out = stocks.outstanding(c, co);
        Object[] top = st.one(c, "SELECT holder, amount FROM " + st.prefix + "shares WHERE company_id = ? AND holder LIKE 'C:%'"
                + " AND holder <> ? ORDER BY amount DESC LIMIT 1", rs -> new Object[] {rs.getString(1), rs.getLong(2)},
                co.id(), co.asHolder().key());
        if (top == null || (Long) top[1] * 2 <= out) {
            return null;
        }
        return st.company(c, Holder.parse((String) top[0]).company(), false);
    }

    public List<Company> children(Connection c, long id) throws SQLException {
        List<Company> out = new ArrayList<>();
        for (Long cid : st.list(c, "SELECT company_id FROM " + st.prefix + "shares WHERE holder = ? AND company_id <> ?",
                rs -> rs.getLong(1), Holder.company(id).key(), id)) {
            Company child = st.company(c, cid, false);
            if (child != null && !child.dissolved()) {
                Company parent = parentOf(c, child);
                if (parent != null && parent.id() == id) {
                    out.add(child);
                }
            }
        }
        return out;
    }

    /** 上に何社あるか（親が無ければ 0）。 */
    public int depthAbove(Connection c, Company co) throws SQLException {
        int d = 0;
        Company cur = parentOf(c, co);
        while (cur != null && d < 10) {
            d++;
            cur = parentOf(c, cur);
        }
        return d;
    }

    /** 自分を含めて下に何階層あるか。 */
    public int heightBelow(Connection c, Company co, int guard) throws SQLException {
        if (guard > 10) {
            return 1;
        }
        int h = 1;
        for (Company child : children(c, co.id())) {
            h = Math.max(h, 1 + heightBelow(c, child, guard + 1));
        }
        return h;
    }

    /** ancestor が co の親・親の親…か。 */
    public boolean isAncestor(Connection c, long ancestor, Company co) throws SQLException {
        Company cur = parentOf(c, co);
        int guard = 0;
        while (cur != null && guard++ < 10) {
            if (cur.id() == ancestor) {
                return true;
            }
            cur = parentOf(c, cur);
        }
        return false;
    }

    /** viewer が co の上の会社の役員なら true（子会社の口座・台帳を見られる）。 */
    public boolean isAncestorOfficer(Connection c, UUID viewer, Company co) throws SQLException {
        Company cur = parentOf(c, co);
        int guard = 0;
        while (cur != null && guard++ < 10) {
            Member m = st.member(c, cur.id(), viewer);
            if (GovernanceService.isOfficer(cur, m)) {
                return true;
            }
            cur = parentOf(c, cur);
        }
        return false;
    }

    /**
     * 会社 buyer が target の株を newHolding 株まで持ってよいか。だめなら CompanyException。
     */
    public void checkAcquisition(Connection c, long buyer, Company target, long newHolding, long now) throws SQLException {
        if (buyer == target.id()) {
            return;
        }
        Company b = st.company(c, buyer, false);
        if (isAncestor(c, target.id(), b)) {
            throw new CompanyException("子会社は親会社（とその上の会社）の株を持てません。");
        }
        long targetOut = stocks.outstanding(c, target);
        long theirs = b.isCorporation() ? stocks.holding(c, b.id(), target.asHolder()) : 0;
        if (theirs > 0) {
            BigDecimal mine = BigDecimal.valueOf(newHolding).divide(BigDecimal.valueOf(Math.max(1, targetOut)), 4, RoundingMode.DOWN);
            BigDecimal other = BigDecimal.valueOf(theirs).divide(BigDecimal.valueOf(Math.max(1, stocks.outstanding(c, b))), 4, RoundingMode.DOWN);
            if (mine.compareTo(settings.crossHoldingMax) > 0 || other.compareTo(settings.crossHoldingMax) > 0) {
                throw new CompanyException("株の持ち合いは、どちらも " + settings.crossHoldingMax.multiply(new BigDecimal(100)).stripTrailingZeros().toPlainString()
                        + "% までです。");
            }
        }
        Company currentParent = parentOf(c, target);
        if (newHolding * 2 > targetOut && (currentParent == null || currentParent.id() != buyer)) {
            int levels = depthAbove(c, b) + 1 + heightBelow(c, target, 0);
            if (levels > settings.maxGroupDepth) {
                throw new CompanyException("グループの階層は " + settings.maxGroupDepth + " 段（親・子・孫）までです。");
            }
            int max = settings.level(b.level()).subsidiaries();
            if (children(c, b.id()).size() >= max) {
                throw new CompanyException(b.display() + " が持てる子会社は " + max + " 社までです（会社レベルで増えます）。");
            }
        }
    }

    /** 持ち株が変わったあと: 子会社になった・大量保有・同業種の企業結合を知らせる。 */
    public void afterHoldingChange(Connection c, Company target, Holder holder, long before, long now) throws SQLException {
        long after = stocks.holding(c, target.id(), holder);
        long out = Math.max(1, stocks.outstanding(c, target));
        String who = stocks.holderName(c, holder);
        if (target.listed()) {
            boolean wasLarge = BigDecimal.valueOf(before).divide(BigDecimal.valueOf(out), 4, RoundingMode.DOWN).compareTo(settings.largeHoldingLine) >= 0;
            boolean isLarge = BigDecimal.valueOf(after).divide(BigDecimal.valueOf(out), 4, RoundingMode.DOWN).compareTo(settings.largeHoldingLine) >= 0;
            if (isLarge && !wasLarge) {
                st.news(c, target.id(), "LARGE", "【大量保有】" + who + " が " + target.display() + " の株を "
                        + pct(after, out) + "% 持ちました。", now);
            }
        }
        if (holder.isCompany() && holder.company() != target.id() && before * 2 <= out && after * 2 > out) {
            Company parent = st.company(c, holder.company(), false);
            st.news(c, target.id(), "GROUP", target.display() + " は " + parent.display() + " の子会社になりました（" + pct(after, out) + "%）。", now);
            st.noticeOfficers(c, target.id(), target.display() + " は " + parent.display() + " の子会社になりました。", now);
            if (parent.industry().name().equals(target.industry().name())) {
                st.adminLog(c, null, target.id(), null, "MERGER_NOTICE", "企業結合の届出: " + parent.display() + " → "
                        + target.display() + "（同じ " + target.industry().label() + "）", now);
                st.news(c, target.id(), "MERGER", "【企業結合の届出】" + parent.display() + " が同じ業種の " + target.display()
                        + " を子会社にしました。運営が審査します。", now);
            }
        }
    }

    private static String pct(long a, long out) {
        return BigDecimal.valueOf(a).multiply(new BigDecimal(100)).divide(BigDecimal.valueOf(out), 2, RoundingMode.DOWN).toPlainString();
    }

    // ------------------------------------------------------------------ 表示

    public List<String> tree(UUID viewer, String tag) throws SQLException {
        return st.db.read(c -> {
            Company co = tag == null ? companies.ctx(c, viewer, null, false).co() : stocks.byTag(c, tag);
            Company root = co;
            int guard = 0;
            for (Company p = parentOf(c, root); p != null && guard++ < 10; p = parentOf(c, p)) {
                root = p;
            }
            List<String> out = new ArrayList<>();
            out.add(root.display() + " グループ");
            walk(c, root, 0, out, co.id());
            List<String> aff = new ArrayList<>();
            for (Object[] r : st.list(c, "SELECT company_id, amount FROM " + st.prefix + "shares WHERE holder = ? AND company_id <> ?",
                    rs -> new Object[] {rs.getLong(1), rs.getLong(2)}, co.asHolder().key(), co.id())) {
                Company t = st.company(c, (Long) r[0], false);
                long outN = Math.max(1, stocks.outstanding(c, t));
                long amount = (Long) r[1];
                if (amount * 2 <= outN && amount * 5 >= outN) {
                    aff.add("§7関連会社: §f" + t.display() + " §7" + pct(amount, outN) + "%");
                }
            }
            out.addAll(aff);
            return out;
        });
    }

    private void walk(Connection c, Company co, int depth, List<String> out, long highlight) throws SQLException {
        Company parent = parentOf(c, co);
        String share = parent == null ? "" : " §7(" + pct(stocks.holding(c, co.id(), parent.asHolder()), Math.max(1, stocks.outstanding(c, co))) + "%)";
        out.add("  ".repeat(depth) + (depth == 0 ? "§6" : "§f└ ") + co.display() + share + (co.id() == highlight ? " §e←" : "")
                + " §8" + co.industry().label());
        if (depth > 5) {
            return;
        }
        for (Company child : children(c, co.id())) {
            walk(c, child, depth + 1, out, highlight);
        }
    }

    // ------------------------------------------------------------------ 子会社の設立

    public long requestCreate(UUID actor, String tag, Industry industry, String childTag, String childName, String presidentName,
                              long now) throws SQLException {
        companies.validateNames(childTag, childName);
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, tag, true);
            if (!x.officer()) {
                throw new CompanyException("子会社の設立は社長・副社長だけが申請できます。");
            }
            if (x.co().status() != CompanyStatus.ACTIVE || x.co().suspended(now)) {
                throw new CompanyException("休眠中・業務停止中はできません。");
            }
            int max = settings.level(x.co().level()).subsidiaries();
            if (children(c, x.co().id()).size() >= max) {
                throw new CompanyException("持てる子会社は " + max + " 社までです（会社レベルで増えます）。");
            }
            if (depthAbove(c, x.co()) + 2 > settings.maxGroupDepth) {
                throw new CompanyException("グループの階層は " + settings.maxGroupDepth + " 段までです。");
            }
            CompanyStorage.PlayerRow pres = presidentName == null ? st.player(c, actor, false) : st.playerByName(c, presidentName);
            if (pres == null) {
                throw new CompanyException(presidentName + " は見つかりません。");
            }
            if (st.companyByTag(c, childTag) != null || st.companyByName(c, childName) != null) {
                throw new CompanyException("その社名かタグはすでに使われています。");
            }
            if (x.co().free(settings.reserveRatio).compareTo(settings.corpCost) < 0) {
                throw new CompanyException("子会社の設立には会社口座から " + Money.format(settings.corpCost) + " が要ります。");
            }
            return gov.request(c, x.co(), x.me(), PendingAction.Kind.SUBSIDIARY_CREATE,
                    industry.name() + "|" + childTag + "|" + childName + "|" + pres.uuid(),
                    "子会社 [" + childTag + "] " + childName + "（" + industry.label() + "、社長 " + pres.name() + "）の設立", now);
        });
    }

    private String runCreate(Connection c, Company parent, PendingAction p, long now, List<Payout> payouts) throws SQLException {
        String[] a = p.payload().split("\\|", 4);
        // 子会社の業種は名前だけ（段は付けない。付けると業種の初期費用を払わずに済んでしまう）
        Industry industry = Industry.plain(a[0]);
        String tag = a[1];
        String name = a[2];
        UUID pres = UUID.fromString(a[3]);
        if (gov.officerBanned(c, pres, now)) {
            return "社長に指名した人が役員欠格中です";
        }
        if (parent.free(settings.reserveRatio).compareTo(settings.corpCost) < 0) {
            return "自由に使える残高が足りません";
        }
        if (children(c, parent.id()).size() >= settings.level(parent.level()).subsidiaries()) {
            return "子会社の上限に達しています";
        }
        if (!st.tryJoinCount(c, pres, settings.maxCompanies)) {
            return "社長に指名した人がすでに " + settings.maxCompanies + " 社に所属しています";
        }
        long id;
        try {
            id = st.insertCompany(c, name, tag, CompanyType.CORPORATION, industry, settings.corpCapital, now, now + settings.feeIntervalMillis);
        } catch (java.sql.SQLIntegrityConstraintViolationException e) {
            st.exec(c, "UPDATE " + st.players + " SET company_count = GREATEST(company_count - 1, 0) WHERE uuid = ?", pres);
            return "その社名かタグはすでに使われています";
        }
        st.moveMoney(c, parent, settings.corpCost.negate(), now, p.requestedBy(), LedgerKind.SUBSIDIARY, "子会社 [" + tag + "] の設立");
        st.insertMember(c, id, pres, Rank.PRESIDENT, now);
        st.insertDefaultRankSettings(c, id);
        Company child = st.company(c, id, true);
        st.moveMoney(c, child, settings.corpCapital, now, null, LedgerKind.FOUND, "資本金（親会社 " + parent.display() + "）");
        stocks.initCorporation(c, st.company(c, id, true), parent.asHolder());
        String text = parent.display() + " が子会社 " + child.display() + "（" + industry.label() + "）を設立しました。";
        st.news(c, id, "FOUND", text, now);
        st.noticeAll(c, parent.id(), text, now);
        st.notice(c, pres, id, child.display() + " の社長に指名されました（親会社 " + parent.display() + "）。", now);
        return null;
    }

    // ------------------------------------------------------------------ グループ内の送金

    /** 完全子会社との間の送金。大口は24時間の猶予つき。 */
    public String transfer(UUID actor, String fromTag, String toTag, BigDecimal amount, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = companies.ctx(c, actor, fromTag, true);
            if (!x.officer()) {
                throw new CompanyException("グループ内の送金は社長・副社長だけができます。");
            }
            Company to = stocks.byTag(c, toTag);
            requireWhollyOwned(c, x.co(), to);
            BigDecimal line = x.co().balance().multiply(settings.largeWithdrawRatio).setScale(2, RoundingMode.DOWN);
            if (amount.compareTo(line) > 0) {
                long id = gov.request(c, x.co(), x.me(), PendingAction.Kind.GROUP_TRANSFER, to.id() + "|" + amount.toPlainString(),
                        to.display() + " へ " + Money.format(amount) + " を送金", now);
                return "大口なので申請しました（#" + id + "、" + GovernanceService.hours(settings.pendingMillis) + "後）。";
            }
            move(c, x.co(), to, amount, actor, now);
            return to.display() + " へ " + Money.format(amount) + " を送りました。";
        });
    }

    private String runTransfer(Connection c, Company from, PendingAction p, long now, List<Payout> payouts) throws SQLException {
        String[] a = p.payload().split("\\|");
        Company to = st.company(c, Long.parseLong(a[0]), false);
        try {
            requireWhollyOwned(c, from, to);
            move(c, from, to, new BigDecimal(a[1]), p.requestedBy(), now);
            return null;
        } catch (CompanyException e) {
            return e.getMessage();
        }
    }

    private void requireWhollyOwned(Connection c, Company a, Company b) throws SQLException {
        if (b == null || b.dissolved() || a.id() == b.id()) {
            throw new CompanyException("送金先が正しくありません。");
        }
        boolean aOwnsB = b.isCorporation() && stocks.holding(c, b.id(), a.asHolder()) == stocks.outstanding(c, b) && stocks.outstanding(c, b) > 0;
        boolean bOwnsA = a.isCorporation() && stocks.holding(c, a.id(), b.asHolder()) == stocks.outstanding(c, a) && stocks.outstanding(c, a) > 0;
        if (!aOwnsB && !bOwnsA) {
            throw new CompanyException("グループ内の送金は、完全子会社（100%）との間だけです。");
        }
    }

    private void move(Connection c, Company from, Company to, BigDecimal amount, UUID actor, long now) throws SQLException {
        gov.debitFree(c, from.id(), amount, now, actor, LedgerKind.GROUP_OUT, "→ " + to.display());
        gov.credit(c, to.id(), amount, now, actor, LedgerKind.GROUP_IN, "← " + from.display());
        st.noticeOfficers(c, to.id(), from.display() + " から " + Money.format(amount) + " が入金されました（グループ内）。", now);
    }
}
