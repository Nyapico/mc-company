package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyStatus;
import net.domcraft.domcompany.model.CompanyType;
import net.domcraft.domcompany.model.Industry;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.model.Perm;
import net.domcraft.domcompany.model.Rank;
import net.domcraft.domcompany.storage.CompanyStorage;
import net.domcraft.domcompany.storage.CompanyStorage.PlayerRow;
import net.domcraft.domcompany.storage.CompanyStorage.RankSetting;

/**
 * 会社・社員・階級の操作。Bukkit に触らない。メインスレッドから呼ばないこと（DB を読む）。
 *
 * <p>書き込む操作はどれも、会社の行を FOR UPDATE で押さえてから権限と状態を読み直す。
 * 先に読んで判断し、あとで書く、という形にしない（3台から同時に来ると判断が古くなる）。
 */
public final class CompanyService {

    /** 操作する人と会社。 */
    public record Ctx(Company co, Member me, Map<Rank, RankSetting> ranks) {
        public boolean officer() {
            return GovernanceService.isOfficer(co, me);
        }

        public boolean can(Perm p) {
            return officer() || p.in(ranks.get(me.rank()).perms());
        }

        /** 権限の上下を比べるときの自分の階級。社長代行は副社長と同じに扱う。 */
        public Rank effectiveRank() {
            if (me.rank() == Rank.PRESIDENT) {
                return Rank.PRESIDENT;
            }
            return officer() ? Rank.VICE : me.rank();
        }

        public String rankName(Rank r) {
            return ranks.get(r).displayName();
        }

        public RankSetting setting(Rank r) {
            return ranks.get(r);
        }
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final GovernanceService gov;
    private StockService stocks;
    private DebtService debts;
    public void setDebts(DebtService debts) { this.debts = debts; }
    private void requireNoDebt(Connection c, UUID uuid) throws SQLException {
        if (debts != null && debts.outstanding(c, uuid).signum() > 0)
            throw new CompanyException("借金が残っている間は会社の設立・加入はできません。");
    }

    public void setStocks(StockService stocks) {
        this.stocks = stocks;
    }

    public CompanyService(Settings settings, CompanyStorage st, GovernanceService gov) {
        this.settings = settings;
        this.st = st;
        this.gov = gov;
    }

    // ------------------------------------------------------------------ 対象の会社を決める

    /**
     * タグを指定されればその会社、なければ操作対象の会社（/company use）、
     * 1社だけならその会社。lock なら会社の行を押さえる。
     */
    public Ctx ctx(Connection c, UUID uuid, String tag, boolean lock) throws SQLException {
        Company co;
        if (tag != null) {
            co = st.companyByTag(c, tag.toUpperCase(Locale.ROOT));
            if (co == null) {
                throw new CompanyException("タグ " + tag + " の会社はありません。");
            }
        } else {
            List<Company> mine = st.companiesOf(c, uuid);
            if (mine.isEmpty()) {
                throw new CompanyException("どの会社にも所属していません。");
            }
            PlayerRow p = st.player(c, uuid, false);
            co = null;
            if (p != null && p.activeCompany() != null) {
                for (Company m : mine) {
                    if (m.id() == p.activeCompany()) {
                        co = m;
                    }
                }
            }
            if (co == null) {
                if (mine.size() > 1) {
                    throw new CompanyException("複数の会社に所属しています。/company use <タグ> で操作する会社を選ぶか、タグを付けてください。");
                }
                co = mine.get(0);
            }
        }
        if (lock) {
            co = st.company(c, co.id(), true);
        }
        Member me = st.member(c, co.id(), uuid);
        if (me == null) {
            throw new CompanyException(co.display() + " の社員ではありません。");
        }
        return new Ctx(co, me, st.rankSettings(c, co.id()));
    }

    public Ctx view(UUID uuid, String tag) throws SQLException {
        return st.db.read(c -> ctx(c, uuid, tag, false));
    }

    void requireOfficer(Ctx x) {
        if (!x.officer()) {
            throw new CompanyException("社長・副社長（または社長代行）だけができる操作です。");
        }
    }

    private void requirePerm(Ctx x, Perm p) {
        if (!x.can(p)) {
            throw new CompanyException(x.rankName(x.me().rank()) + " には「" + p.label() + "」の権限がありません。");
        }
    }

    /** 休眠中・業務停止中にはできない操作。 */
    void requireActive(Company co, long now) {
        if (co.status() == CompanyStatus.DORMANT) {
            throw new CompanyException(co.display() + " は休眠中です（維持費の未払い）。入金して次の維持費を払うと戻ります。");
        }
        if (co.suspended(now)) {
            throw new CompanyException(co.display() + " は運営による業務停止中です。");
        }
    }

    /** 給与の未払いが続いている会社は新規採用できない（会社の法律の「給与の未払い」）。 */
    private void requireHiring(Company co) {
        if (co.payrollStreak() >= settings.hiringBlockAfterUnpaid) {
            throw new CompanyException(co.display() + " は給与の未払いが続いているため、新規採用が止まっています。");
        }
    }

    private PlayerRow playerByName(Connection c, String name) throws SQLException {
        PlayerRow p = st.playerByName(c, name);
        if (p == null) {
            throw new CompanyException(name + " は見つかりません（一度でもログインしている必要があります）。");
        }
        return p;
    }

    private Member memberByName(Connection c, Company co, String name) throws SQLException {
        Member m = st.member(c, co.id(), playerByName(c, name).uuid());
        if (m == null) {
            throw new CompanyException(name + " は " + co.display() + " の社員ではありません。");
        }
        return m;
    }

    // ------------------------------------------------------------------ 設立

    public BigDecimal foundingCost(CompanyType type) {
        return type == CompanyType.CORPORATION ? settings.corpCost : settings.soleCost;
    }

    /** 設立費 + 業種の初期費用。 */
    public BigDecimal foundingCost(CompanyType type, Industry industry) {
        return foundingCost(type).add(settings.industryCost(industry));
    }

    public BigDecimal foundingCapital(CompanyType type) {
        return type == CompanyType.CORPORATION ? settings.corpCapital : settings.soleCapital;
    }

    /** お金を引く前の下調べ。通らなければ CompanyException。 */
    public void validateCreate(UUID uuid, String tag, String name) throws SQLException {
        validateNames(tag, name);
        st.db.read(c -> {
            requireNoDebt(c, uuid);
            PlayerRow p = st.player(c, uuid, false);
            if (p != null && p.companyCount() >= settings.maxCompanies) {
                throw new CompanyException("所属できる会社は " + settings.maxCompanies + " 社までです。");
            }
            if (st.companyByTag(c, tag) != null) {
                throw new CompanyException("タグ " + tag + " はすでに使われています。");
            }
            if (st.companyByName(c, name) != null) {
                throw new CompanyException("社名「" + name + "」はすでに使われています。");
            }
            return null;
        });
    }

    public void validateNames(String tag, String name) {
        if (!settings.tagPattern.matcher(tag).matches()) {
            throw new CompanyException("タグは英大文字と数字で 2〜5 文字にしてください（例: DOM）。");
        }
        if (!settings.namePattern.matcher(name).matches()) {
            throw new CompanyException("社名に使えない文字が入っているか、長さが 2〜16 文字ではありません。");
        }
        if (settings.containsNgWord(name) || settings.containsNgWord(tag)) {
            throw new CompanyException("社名かタグに使えない語が含まれています。");
        }
    }

    /** 設立する。設立費は呼ぶ側が本人から引いてあること。失敗したら呼ぶ側が返金する。 */
    public Company create(UUID uuid, String playerName, CompanyType type, Industry industry, String tag, String name,
                          long now) throws SQLException {
        validateNames(tag, name);
        validateIndustryName(industry.name());
        validateIndustry(type, industry);
        BigDecimal capital = foundingCapital(type);
        return st.db.tx(c -> {
            st.upsertPlayer(c, uuid, playerName, now);
            requireNoDebt(c, uuid);
            if (gov.officerBanned(c, uuid, now)) {
                throw new CompanyException("運営の処分により、いまは会社の社長・副社長になれません（設立もできません）。");
            }
            if (!st.tryJoinCount(c, uuid, settings.maxCompanies)) {
                throw new CompanyException("所属できる会社は " + settings.maxCompanies + " 社までです。");
            }
            long id;
            try {
                id = st.insertCompany(c, name, tag, type, industry, capital, now, now + settings.feeIntervalMillis);
            } catch (SQLIntegrityConstraintViolationException e) {
                throw new CompanyException("その社名かタグはすでに使われています。");
            }
            st.insertMember(c, id, uuid, Rank.PRESIDENT, now);
            st.insertDefaultRankSettings(c, id);
            Company co = st.company(c, id, true);
            st.moveMoney(c, co, capital, now, uuid, LedgerKind.FOUND, "資本金");
            if (type == CompanyType.CORPORATION && settings.stockEnabled && stocks != null) {
                stocks.initCorporation(c, st.company(c, id, true), net.domcraft.domcompany.model.Holder.player(uuid));
            }
            PlayerRow p = st.player(c, uuid, false);
            if (p != null && p.activeCompany() == null) {
                st.setActive(c, uuid, id);
            }
            co = st.company(c, id, false);
            st.news(c, id, "FOUND", co.display() + "（" + type.label() + "・" + industry.label() + "）が " + playerName
                    + " によって設立されました。", now);
            return co;
        });
    }

    // ------------------------------------------------------------------ 社員

    public String invite(UUID actor, String tag, String targetName, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = ctx(c, actor, tag, true);
            requirePerm(x, Perm.INVITE);
            requireActive(x.co(), now);
            requireHiring(x.co());
            PlayerRow target = playerByName(c, targetName);
            if (st.member(c, x.co().id(), target.uuid()) != null) {
                throw new CompanyException(target.name() + " はすでに社員です。");
            }
            int cap = settings.level(x.co().level()).memberCap();
            if (st.countMembers(c, x.co().id()) >= cap) {
                throw new CompanyException("人数が上限（" + cap + "人）です。会社レベルを上げると増えます。");
            }
            st.upsertInvite(c, x.co().id(), target.uuid(), actor, now + settings.inviteMillis);
            st.notice(c, target.uuid(), x.co().id(), x.me().name() + " から " + x.co().display() + " に招待されました。"
                    + "入るなら /company accept " + x.co().tag() + "（" + GovernanceService.hours(settings.inviteMillis) + "以内）", now);
            return target.name() + " を " + x.co().display() + " に招待しました。";
        });
    }

    public Company accept(UUID uuid, String playerName, String tag, long now) throws SQLException {
        return st.db.tx(c -> {
            requireNoDebt(c, uuid);
            Company co = st.companyByTag(c, tag.toUpperCase(Locale.ROOT));
            if (co == null) {
                throw new CompanyException("タグ " + tag + " の会社はありません。");
            }
            co = st.company(c, co.id(), true);
            CompanyStorage.Invite inv = st.invite(c, co.id(), uuid);
            if (inv == null || inv.expiresAt() <= now) {
                throw new CompanyException(co.display() + " からの有効な招待はありません。");
            }
            requireActive(co, now);
            requireHiring(co);
            if (st.member(c, co.id(), uuid) != null) {
                throw new CompanyException("すでに " + co.display() + " の社員です。");
            }
            int cap = settings.level(co.level()).memberCap();
            if (st.countMembers(c, co.id()) >= cap) {
                throw new CompanyException(co.display() + " は人数が上限（" + cap + "人）です。");
            }
            st.upsertPlayer(c, uuid, playerName, now);
            if (!st.tryJoinCount(c, uuid, settings.maxCompanies)) {
                throw new CompanyException("所属できる会社は " + settings.maxCompanies + " 社までです。");
            }
            st.insertMember(c, co.id(), uuid, settings.joinRank, now);
            st.deleteInvite(c, co.id(), uuid);
            PlayerRow p = st.player(c, uuid, false);
            if (p != null && p.activeCompany() == null) {
                st.setActive(c, uuid, co.id());
            }
            st.noticeAll(c, co.id(), playerName + " が " + co.display() + " に入社しました。", now);
            return co;
        });
    }

    public void deny(UUID uuid, String tag) throws SQLException {
        st.db.tx(c -> {
            Company co = st.companyByTag(c, tag.toUpperCase(Locale.ROOT));
            if (co == null || st.invite(c, co.id(), uuid) == null) {
                throw new CompanyException("その会社からの招待はありません。");
            }
            st.deleteInvite(c, co.id(), uuid);
            return null;
        });
    }

    public Company leave(UUID uuid, String tag, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = ctx(c, uuid, tag, true);
            if (x.me().rank() == Rank.PRESIDENT) {
                throw new CompanyException("社長は脱退できません。先に /company transfer で社長を交代するか、/company disband で解散してください。");
            }
            removeMember(c, x.co(), x.me());
            st.noticeAll(c, x.co().id(), x.me().name() + " が " + x.co().display() + " を退社しました。", now);
            return x.co();
        });
    }

    public String kick(UUID actor, String tag, String targetName, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = ctx(c, actor, tag, true);
            requirePerm(x, Perm.KICK);
            Member target = memberByName(c, x.co(), targetName);
            if (target.uuid().equals(actor)) {
                throw new CompanyException("自分は除名できません。/company leave を使ってください。");
            }
            if (target.rank().isOfficer()) {
                throw new CompanyException("社長・副社長は除名できません。副社長は先に /company vice remove で解任してください。");
            }
            if (!x.effectiveRank().isAbove(target.rank())) {
                throw new CompanyException("自分より下の階級の人だけ除名できます。");
            }
            removeMember(c, x.co(), target);
            st.notice(c, target.uuid(), x.co().id(), x.co().display() + " から除名されました（" + x.me().name() + "）。", now);
            st.noticeAll(c, x.co().id(), target.name() + " が " + x.co().display() + " から除名されました（" + x.me().name() + "）。", now);
            return target.name() + " を除名しました。";
        });
    }

    private void removeMember(Connection c, Company co, Member m) throws SQLException {
        st.deleteMember(c, co.id(), m.uuid());
        st.leaveCount(c, m.uuid(), co.id());
        // その人を対象にした申請（社長交代・副社長の任免）と、その人の大口出金は意味がなくなる
        st.exec(c, "UPDATE " + st.pending + " SET status = 'CANCELLED', note = ? WHERE company_id = ? AND status = 'PENDING'"
                + " AND (payload = ? OR (kind = 'LARGE_WITHDRAW' AND requested_by = ?))",
                "対象者が退社・除名された", co.id(), m.uuid().toString(), m.uuid());
        if (m.uuid().equals(co.actingUuid())) {
            st.exec(c, "UPDATE " + st.companies + " SET acting_uuid = NULL WHERE id = ?", co.id());
        }
    }

    /** 幹部・平社員・見習いの間での階級変更。副社長の任免と社長交代は重大操作。 */
    public String setRank(UUID actor, String tag, String targetName, Rank rank, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = ctx(c, actor, tag, true);
            requirePerm(x, Perm.PROMOTE);
            if (x.co().status() == CompanyStatus.DORMANT) {
                throw new CompanyException("休眠中は階級を変えられません。");
            }
            if (rank.isOfficer()) {
                throw new CompanyException("副社長の任命は /company vice add、社長の交代は /company transfer（どちらも24時間の猶予つき）です。");
            }
            Member target = memberByName(c, x.co(), targetName);
            if (target.rank().isOfficer()) {
                throw new CompanyException("社長・副社長の階級はここでは変えられません。");
            }
            Rank mine = x.effectiveRank();
            if (!mine.isAbove(target.rank()) || !mine.isAbove(rank)) {
                throw new CompanyException("自分より下の階級の人を、自分より下の階級にだけ変えられます。");
            }
            st.setRank(c, x.co().id(), target.uuid(), rank);
            st.notice(c, target.uuid(), x.co().id(), x.co().display() + " での階級が " + x.rankName(rank) + " になりました。", now);
            return target.name() + " を " + x.rankName(rank) + " にしました。";
        });
    }

    public Company use(UUID uuid, String tag) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = ctx(c, uuid, tag, false);
            st.setActive(c, uuid, x.co().id());
            return x.co();
        });
    }

    // ------------------------------------------------------------------ 重大操作

    public long requestMajor(UUID actor, String tag, PendingAction.Kind kind, String targetName, long now)
            throws SQLException {
        return st.db.tx(c -> {
            Ctx x = ctx(c, actor, tag, true);
            requireOfficer(x);
            if (kind != PendingAction.Kind.DISBAND && x.co().status() == CompanyStatus.DORMANT) {
                throw new CompanyException("休眠中にできる重大操作は解散だけです。");
            }
            switch (kind) {
                case DISBAND -> {
                    return gov.request(c, x.co(), x.me(), kind, "", "解散", now);
                }
                case TRANSFER_PRESIDENT -> {
                    Member t = memberByName(c, x.co(), targetName);
                    if (t.rank() == Rank.PRESIDENT) {
                        throw new CompanyException(t.name() + " はすでに社長です。");
                    }
                    if (gov.officerBanned(c, t.uuid(), now)) {
                        throw new CompanyException(t.name() + " は運営の処分で役員になれません。");
                    }
                    return gov.request(c, x.co(), x.me(), kind, t.uuid().toString(), "社長を " + t.name() + " に交代", now);
                }
                case APPOINT_VICE -> {
                    Member t = memberByName(c, x.co(), targetName);
                    if (t.rank().isOfficer()) {
                        throw new CompanyException(t.name() + " はすでに社長か副社長です。");
                    }
                    if (gov.officerBanned(c, t.uuid(), now)) {
                        throw new CompanyException(t.name() + " は運営の処分で役員になれません。");
                    }
                    if (st.countRank(c, x.co().id(), Rank.VICE) >= settings.viceMax) {
                        throw new CompanyException("副社長は " + settings.viceMax + " 人までです。");
                    }
                    return gov.request(c, x.co(), x.me(), kind, t.uuid().toString(), t.name() + " を副社長に任命", now);
                }
                case DISMISS_VICE -> {
                    Member t = memberByName(c, x.co(), targetName);
                    if (t.rank() != Rank.VICE) {
                        throw new CompanyException(t.name() + " は副社長ではありません。");
                    }
                    return gov.request(c, x.co(), x.me(), kind, t.uuid().toString(), t.name() + " を副社長から解任", now);
                }
                default -> throw new CompanyException("この操作はここからは申請できません。");
            }
        });
    }

    // ------------------------------------------------------------------ レベル・形・業種

    public String levelUp(UUID actor, String tag, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = ctx(c, actor, tag, true);
            requireOfficer(x);
            requireActive(x.co(), now);
            Settings.Level next = settings.nextLevel(x.co().level());
            if (next == null) {
                throw new CompanyException("すでに最大レベルです。");
            }
            int members = st.countMembers(c, x.co().id());
            long days = (now - x.co().createdAt()) / Settings.DAY;
            StringBuilder lack = new StringBuilder();
            if (members < next.minMembers()) {
                lack.append(" 社員 ").append(members).append("/").append(next.minMembers()).append("人");
            }
            if (days < next.minDays()) {
                lack.append(" 設立から ").append(days).append("/").append(next.minDays()).append("日");
            }
            BigDecimal free = x.co().free(settings.reserveRatio);
            if (free.compareTo(next.cost()) < 0) {
                lack.append(" 昇格費 ").append(Money.format(free)).append("/").append(Money.format(next.cost()));
            }
            if (lack.length() > 0) {
                throw new CompanyException("Lv" + next.level() + " に上げる条件が足りません:" + lack);
            }
            if (next.cost().signum() > 0) {
                st.moveMoney(c, x.co(), next.cost().negate(), now, actor, LedgerKind.LEVELUP, "Lv" + next.level() + " への昇格");
            }
            st.exec(c, "UPDATE " + st.companies + " SET level = ? WHERE id = ?", next.level(), x.co().id());
            String text = x.co().display() + " が Lv" + next.level() + " になりました（人数上限 " + next.memberCap()
                    + "人・維持費 週 " + Money.format(next.weeklyFee()) + "）。";
            st.noticeAll(c, x.co().id(), text, now);
            st.news(c, x.co().id(), "LEVEL", text, now);
            return text;
        });
    }

    public String changeType(UUID actor, String tag, CompanyType type, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = ctx(c, actor, tag, true);
            requireOfficer(x);
            requireActive(x.co(), now);
            if (x.co().type() == type) {
                throw new CompanyException("すでに " + type.label() + " です。");
            }
            if (type == CompanyType.CORPORATION) {
                if (x.co().free(settings.reserveRatio).compareTo(settings.toCorpCost) < 0) {
                    throw new CompanyException("法人への変更には会社口座から " + Money.format(settings.toCorpCost) + " が要ります。");
                }
                Company after = x.co();
                if (settings.toCorpCost.signum() > 0) {
                    st.moveMoney(c, after, settings.toCorpCost.negate(), now, actor, LedgerKind.TYPE_CHANGE, "法人への変更");
                }
                st.exec(c, "UPDATE " + st.companies + " SET type = 'CORPORATION', capital = capital + ? WHERE id = ?",
                        settings.toCorpCapitalAdd, x.co().id());
                if (settings.stockEnabled && stocks != null) {
                    Member pres = null;
                    for (Member m : st.members(c, x.co().id())) {
                        if (m.rank() == Rank.PRESIDENT) {
                            pres = m;
                        }
                    }
                    stocks.initCorporation(c, st.company(c, x.co().id(), true),
                            net.domcraft.domcompany.model.Holder.player(pres == null ? actor : pres.uuid()));
                }
            } else {
                if (x.co().industry().bank()) {
                    throw new CompanyException("銀行は法人だけが持てます。先に業種から銀行を外してください。");
                }
                if (stocks != null) {
                    stocks.dropCorporation(c, x.co());
                }
                st.exec(c, "UPDATE " + st.companies + " SET type = 'SOLE' WHERE id = ?", x.co().id());
            }
            String text = x.co().display() + " は " + type.label() + " になりました。";
            st.noticeAll(c, x.co().id(), text, now);
            st.news(c, x.co().id(), "TYPE", text, now);
            return text;
        });
    }

    // ------------------------------------------------------------------ 業種

    /** 設立・変更で打たれた業種名を読む。ひな形の名前ならその構成、それ以外は名前だけ（特典なし）。 */
    public Industry parseIndustry(String text) {
        Industry preset = settings.preset(text);
        if (preset != null) {
            return preset;
        }
        String name = text == null ? "" : text.replace("§", "").replace("&", "").trim();
        validateIndustryName(name);
        return Industry.plain(name);
    }

    public void validateIndustryName(String name) {
        if (!settings.namePattern.matcher(name).matches()) {
            throw new CompanyException("業種名に使えない文字が入っているか、長さが 2〜16 文字ではありません。");
        }
        if (settings.containsNgWord(name)) {
            throw new CompanyException("業種名に使えない語が含まれています。");
        }
    }

    /** 構成の上限・形（銀行は法人だけ）を確かめる。 */
    public void validateIndustry(CompanyType type, Industry industry) {
        for (Industry.Option o : Industry.Option.values()) {
            int max = settings.industryMax(o);
            if (industry.level(o) > max) {
                throw new CompanyException(o.label() + " は " + max + " 段までです。");
            }
        }
        if (industry.bank() && type != CompanyType.CORPORATION) {
            throw new CompanyException("銀行は法人だけが持てます。");
        }
    }

    /** 業種の変更にかかる額（上げた分の差額。下げても返らない）。 */
    public BigDecimal industryChangeCost(Industry from, Industry to) {
        return settings.industryCost(to).subtract(settings.industryCost(from)).max(BigDecimal.ZERO);
    }

    /**
     * 業種を変える（名前・段）。社長・副社長だけ。差額を会社口座から払う（消滅）。
     * expected は確認のときに見せた額。その間に構成が変わって額が変わっていたら断る。
     */
    public String changeIndustry(UUID actor, String tag, Industry next, BigDecimal expected, long now) throws SQLException {
        return st.db.tx(c -> {
            Ctx x = ctx(c, actor, tag, true);
            requireOfficer(x);
            requireActive(x.co(), now);
            Company co = x.co();
            Industry cur = co.industry();
            if (cur.equals(next)) {
                throw new CompanyException("いまと同じ業種です。");
            }
            validateIndustryName(next.name());
            validateIndustry(co.type(), next);
            Long last = co.industryChangedAt();
            if (last != null && now - last < settings.industryCooldownMillis) {
                long left = (settings.industryCooldownMillis - (now - last) + Settings.DAY - 1) / Settings.DAY;
                throw new CompanyException("業種は前回の変更から " + (settings.industryCooldownMillis / Settings.DAY)
                        + " 日は変えられません（あと " + left + " 日）。");
            }
            // 下げる項目で、いま使っている分がはみ出さないか
            if (next.vault() < cur.vault()) {
                int pages = settings.vaultPages(co.level(), next);
                Integer used = st.one(c, "SELECT COUNT(*) FROM " + st.prefix + "vault_pages WHERE company_id = ? AND page > ?"
                        + " AND data IS NOT NULL", rs -> rs.getInt(1), co.id(), pages);
                if (used != null && used > 0) {
                    throw new CompanyException("倉庫の " + (pages + 1) + " ページ目以降に物が残っています。空にしてから下げてください。");
                }
                Integer open = st.one(c, "SELECT COUNT(*) FROM " + st.prefix + "vault_locks WHERE company_id = ? AND page > ? AND expires_at > ?",
                        rs -> rs.getInt(1), co.id(), pages, now);
                if (open != null && open > 0) {
                    throw new CompanyException("倉庫の " + (pages + 1) + " ページ目以降を誰かが開いています。閉じてから下げてください。");
                }
            }
            if (cur.bank() && !next.bank()) {
                Integer loans = st.one(c, "SELECT COUNT(*) FROM " + st.prefix + "loans WHERE lender = ? AND status IN ('OFFERED', 'ACTIVE', 'LATE')",
                        rs -> rs.getInt(1), co.id());
                if (co.depositsTotal().signum() > 0 || (loans != null && loans > 0)) {
                    throw new CompanyException("預金か貸付が残っている間は、銀行を外せません。");
                }
            }
            if (next.lease() < cur.lease()) {
                Integer leases = st.one(c, "SELECT COUNT(*) FROM " + st.prefix + "leases WHERE company_id = ? AND status IN ('ACTIVE', 'NOTICE')",
                        rs -> rs.getInt(1), co.id());
                int max = settings.maxLeases(co.level(), next);
                if (leases != null && leases > max) {
                    throw new CompanyException("借りている区画が " + leases + " あります。" + max + " 以下にしてから下げてください。");
                }
            }
            BigDecimal cost = industryChangeCost(cur, next);
            if (expected != null && cost.compareTo(expected) != 0) {
                throw new CompanyException("費用が変わりました（いま " + Money.format(cost) + "）。もう一度確かめてください。");
            }
            if (co.free(settings.reserveRatio).compareTo(cost) < 0) {
                throw new CompanyException("業種の変更には会社口座から " + Money.format(cost) + " が要ります。");
            }
            if (cost.signum() > 0) {
                st.moveMoney(c, co, cost.negate(), now, actor, LedgerKind.INDUSTRY_CHANGE,
                        cur.label() + "（" + cur.summary() + "）→ " + next.label() + "（" + next.summary() + "）");
            }
            st.updateIndustry(c, co.id(), next, now);
            String text = co.display() + " の業種が " + next.label() + "（" + next.summary() + "）になりました。";
            st.noticeAll(c, co.id(), text, now);
            st.news(c, co.id(), "INDUSTRY", text, now);
            return text;
        });
    }

    /** 業種の説明（いまの構成・段ごとの次の費用）。 */
    public java.util.List<String> industryLines(Company co) {
        Industry i = co.industry();
        java.util.List<String> out = new java.util.ArrayList<>();
        out.add(co.display() + " の業種: §f" + i.label() + " §7（" + i.summary() + "）");
        out.add("§7業種の維持費: §f週 " + Money.format(settings.industryWeekly(i)) + " §7（会社レベルの分 "
                + Money.format(settings.level(co.level()).weeklyFee()) + " に上乗せ）");
        for (Industry.Option o : Industry.Option.values()) {
            int lv = i.level(o);
            int max = settings.industryMax(o);
            String next;
            if (lv >= max) {
                next = "§8最大";
            } else {
                Industry up = i.with(o, lv + 1);
                next = "§7次の段 +" + Money.format(settings.industryCost(up).subtract(settings.industryCost(i)))
                        + " ・週 +" + Money.format(settings.industryWeekly(up).subtract(settings.industryWeekly(i)));
            }
            out.add("§e" + o.key() + " §f" + o.label() + " " + lv + "/" + max + " §8(" + o.step() + ") " + next);
        }
        return out;
    }
}
