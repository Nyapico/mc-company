package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.command.Views;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.Holder;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.Rank;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 株主総会（臨時総会だけ）。
 *
 * <ul>
 *   <li>議案を出せるのは役員か、3% 以上を持つ株主（少数株主権）</li>
 *   <li>議決権は議案を出した瞬間の株主名簿で決める（あとで株を動かしても票は増えない）。自己株式には議決権が無い</li>
 *   <li>投票期間は 48 時間。投票された株が議決権の 1/3 に届かなければ不成立（定足数の代わり）</li>
 *   <li>普通決議は賛成が反対より多い、特別決議は投票の 2/3 以上の賛成</li>
 *   <li>会社が持つ株は、その会社の社長・副社長が -c を付けて投票する</li>
 * </ul>
 */
public final class MeetingService {

    public enum Kind {
        ELECT("社長の選任", false),
        DISMISS("社長の解任", false),
        DISSOLVE("解散", true),
        AUTHORIZE("発行できる株数の変更（定款変更）", true),
        REDUCE("減資", true),
        DISCOUNT_ISSUE("有利な価格での新株発行", true);

        final String label;
        final boolean special;

        Kind(String label, boolean special) {
            this.label = label;
            this.special = special;
        }
    }

    private final Settings settings;
    private final CompanyStorage st;
    private final CompanyService companies;
    private final GovernanceService gov;
    private final StockService stocks;
    private final String meetings;
    private final String rights;

    public MeetingService(Settings settings, CompanyStorage st, CompanyService companies, GovernanceService gov, StockService stocks) {
        this.settings = settings;
        this.st = st;
        this.companies = companies;
        this.gov = gov;
        this.stocks = stocks;
        this.meetings = st.prefix + "meetings";
        this.rights = st.prefix + "meeting_rights";
    }

    public static Kind parseKind(String s) {
        return switch (s.toLowerCase(Locale.ROOT)) {
            case "elect", "選任" -> Kind.ELECT;
            case "dismiss", "解任" -> Kind.DISMISS;
            case "dissolve", "解散" -> Kind.DISSOLVE;
            case "authorize", "定款" -> Kind.AUTHORIZE;
            case "reduce", "減資" -> Kind.REDUCE;
            case "discountissue", "有利発行" -> Kind.DISCOUNT_ISSUE;
            default -> throw new CompanyException("議案は elect <名前> / dismiss / dissolve / authorize <株数> / reduce <金額> / discountissue <相手> <株数> <1株の値段> です。");
        };
    }

    /** 議案を出す。args は議案ごとの引数。 */
    public long propose(UUID actor, String tag, Kind kind, String[] args, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = stocks.byTag(c, tag);
            co = st.company(c, co.id(), true);
            StockService.requireCorp(co);
            Member m = st.member(c, co.id(), actor);
            long outN = stocks.outstanding(c, co);
            long mine = stocks.holding(c, co.id(), Holder.player(actor));
            boolean holderOk = outN > 0 && BigDecimal.valueOf(mine).divide(BigDecimal.valueOf(outN), 4, RoundingMode.DOWN)
                    .compareTo(settings.proposalThreshold) >= 0;
            if (!GovernanceService.isOfficer(co, m) && !holderOk) {
                throw new CompanyException("議案を出せるのは役員か、" + settings.proposalThreshold.multiply(new BigDecimal(100)).stripTrailingZeros().toPlainString()
                        + "% 以上を持つ株主です。");
            }
            String payload;
            String what;
            switch (kind) {
                case ELECT -> {
                    CompanyStorage.PlayerRow p = st.playerByName(c, need(args, 0, "elect <名前>"));
                    if (p == null) {
                        throw new CompanyException(args[0] + " は見つかりません。");
                    }
                    payload = p.uuid().toString();
                    what = p.name() + " を社長に選ぶ";
                }
                case DISMISS -> {
                    payload = "";
                    what = "いまの社長を解任する";
                }
                case DISSOLVE -> {
                    payload = "";
                    what = "会社を解散する";
                }
                case AUTHORIZE -> {
                    long n = Long.parseLong(need(args, 0, "authorize <株数>"));
                    if (n < co.sharesIssued()) {
                        throw new CompanyException("発行済（" + co.sharesIssued() + " 株）より少なくはできません。");
                    }
                    payload = String.valueOf(n);
                    what = "発行できる株数を " + n + " 株にする";
                }
                case REDUCE -> {
                    BigDecimal a = Money.parse(need(args, 0, "reduce <金額>"));
                    if (a.compareTo(co.capital()) > 0) {
                        throw new CompanyException("資本金（" + Money.format(co.capital()) + "）より多くは減らせません。");
                    }
                    payload = a.toPlainString();
                    what = "資本金を " + Money.format(a) + " 減らす（減らした分は配当に回せるようになる）";
                }
                case DISCOUNT_ISSUE -> {
                    Holder target = stocks.parseHolder(c, need(args, 0, "discountissue <相手> <株数> <1株の値段>"));
                    long n = Long.parseLong(need(args, 1, "discountissue <相手> <株数> <1株の値段>"));
                    BigDecimal price = Money.parse(need(args, 2, "discountissue <相手> <株数> <1株の値段>"));
                    stocks.checkIssue(c, co, n, price, true);
                    payload = target.key() + "|" + n + "|" + price.toPlainString();
                    what = stocks.holderName(c, target) + " に新株 " + n + " 株を 1株 " + Money.format(price) + " で割り当てる";
                }
                default -> throw new CompanyException("未対応の議案です。");
            }
            long id = st.insert(c, "INSERT INTO " + meetings + " (company_id, kind, payload, special, proposer, start_at, end_at, status)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN')", co.id(), kind.name(), payload, kind.special ? 1 : 0,
                    Holder.player(actor).key(), now, now + settings.meetingMillis);
            long total = 0;
            for (Map.Entry<Holder, Long> e : stocks.holders(c, co.id())) {
                if (e.getKey().equals(co.asHolder())) {
                    continue;
                }
                st.exec(c, "INSERT INTO " + rights + " (meeting_id, holder, shares) VALUES (?, ?, ?)", id, e.getKey().key(), e.getValue());
                total += e.getValue();
                stocks.notifyHolder(c, e.getKey(), co.id(), co.display() + " の株主総会 #" + id + "（" + kind.label
                        + (kind.special ? "・特別決議" : "") + "）: " + what + "。投票は /company meeting vote " + id + " yes|no"
                        + (e.getKey().isCompany() ? " -c" : "") + "（" + GovernanceService.hours(settings.meetingMillis) + "以内）", now);
            }
            st.exec(c, "UPDATE " + meetings + " SET rights = ?, note = ? WHERE id = ?", total, CompanyStorage.trim(what, 255), id);
            st.news(c, co.id(), "MEETING", co.display() + " の株主総会 #" + id + " が始まりました: " + what
                    + (kind.special ? "（特別決議）" : "（普通決議）"), now);
            return id;
        });
    }

    public String vote(UUID actor, boolean asCompany, long meetingId, boolean yes, long now) throws SQLException {
        return st.db.tx(c -> {
            Object[] m = st.one(c, "SELECT company_id, status, end_at FROM " + meetings + " WHERE id = ? FOR UPDATE",
                    rs -> new Object[] {rs.getLong(1), rs.getString(2), rs.getLong(3)}, meetingId);
            if (m == null || !"OPEN".equals(m[1]) || (Long) m[2] <= now) {
                throw new CompanyException("投票できる総会ではありません（#" + meetingId + "）。");
            }
            Holder h = stocks.actorHolder(c, actor, asCompany);
            Long shares = st.one(c, "SELECT shares FROM " + rights + " WHERE meeting_id = ? AND holder = ?", rs -> rs.getLong(1), meetingId, h.key());
            if (shares == null) {
                throw new CompanyException("この総会の議決権がありません（議案が出た時点の株主だけ）。");
            }
            st.exec(c, "UPDATE " + rights + " SET vote = ? WHERE meeting_id = ? AND holder = ?", yes ? "Y" : "N", meetingId, h.key());
            return "総会 #" + meetingId + " に " + shares + " 株ぶん" + (yes ? "賛成" : "反対") + "しました（期限までは変えられます）。";
        });
    }

    public List<String> list(UUID viewer, String tag) throws SQLException {
        return st.db.read(c -> {
            Company co = tag == null ? companies.ctx(c, viewer, null, false).co() : stocks.byTag(c, tag);
            List<String> out = new ArrayList<>();
            out.add(co.display() + " の株主総会");
            for (Object[] r : st.list(c, "SELECT id, kind, status, end_at, note, rights FROM " + meetings + " WHERE company_id = ? ORDER BY id DESC LIMIT 8",
                    rs -> new Object[] {rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5), rs.getLong(6)}, co.id())) {
                long id = (Long) r[0];
                long[] t = tally(c, id);
                Kind k = Kind.valueOf((String) r[1]);
                String status = switch ((String) r[2]) {
                    case "OPEN" -> "§e投票中（" + Views.time((Long) r[3], settings.zone) + " まで）";
                    case "PASSED" -> "§a可決";
                    case "REJECTED" -> "§c否決";
                    case "NO_QUORUM" -> "§7不成立（投票が足りない）";
                    default -> "§7" + r[2];
                };
                out.add("§f#" + id + " " + k.label + (k.special ? "（特別）" : "") + " §7" + r[4]);
                out.add("   " + status + " §7賛成 " + t[0] + " / 反対 " + t[1] + " / 議決権 " + r[5]
                        + " §8→ 可決すると: " + effect(k));
            }
            if (out.size() == 1) {
                out.add("§7ありません。議案: /company meeting propose <議案> ...（/company meeting help）");
            }
            return out;
        });
    }

    private static String effect(Kind k) {
        return switch (k) {
            case ELECT -> "その人が社長になる";
            case DISMISS -> "社長が平社員になり、副社長などが社長になる";
            case DISSOLVE -> "会社が解散し、残った財産を株数で分ける";
            case AUTHORIZE -> "新しく発行できる株の上限が変わる";
            case REDUCE -> "資本金が減り、配当に回せる額が増える";
            case DISCOUNT_ISSUE -> "安い値段で新株を割り当てられる（既存の株主の持ち分は薄まる）";
        };
    }

    private long[] tally(Connection c, long id) throws SQLException {
        long yes = 0;
        long no = 0;
        for (Object[] r : st.list(c, "SELECT vote, shares FROM " + rights + " WHERE meeting_id = ? AND vote IS NOT NULL",
                rs -> new Object[] {rs.getString(1), rs.getLong(2)}, id)) {
            if ("Y".equals(r[0])) {
                yes += (Long) r[1];
            } else {
                no += (Long) r[1];
            }
        }
        return new long[] {yes, no};
    }

    /** 期限が来た総会を締める（定期処理）。 */
    public List<Payout> closeDue(long now) throws SQLException {
        List<Payout> payouts = new ArrayList<>();
        List<Long> due = st.db.read(c -> st.list(c, "SELECT id FROM " + meetings + " WHERE status = 'OPEN' AND end_at <= ?",
                rs -> rs.getLong(1), now));
        for (long id : due) {
            payouts.addAll(st.db.tx(c -> close(c, id, now)));
        }
        return payouts;
    }

    private List<Payout> close(Connection c, long id, long now) throws SQLException {
        List<Payout> payouts = new ArrayList<>();
        Object[] m = st.one(c, "SELECT company_id, kind, payload, special, status, rights, end_at FROM " + meetings + " WHERE id = ? FOR UPDATE",
                rs -> new Object[] {rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4) != 0, rs.getString(5),
                        rs.getLong(6), rs.getLong(7)}, id);
        if (m == null || !"OPEN".equals(m[4]) || (Long) m[6] > now) {
            return payouts;
        }
        Company co = st.company(c, (Long) m[0], true);
        Kind kind = Kind.valueOf((String) m[1]);
        long[] t = tally(c, id);
        long cast = t[0] + t[1];
        long total = (Long) m[5];
        String status;
        if (co == null || co.dissolved()) {
            status = "CANCELLED";
        } else if (total == 0 || BigDecimal.valueOf(cast).divide(BigDecimal.valueOf(total), 4, RoundingMode.DOWN).compareTo(settings.meetingMinTurnout) < 0) {
            status = "NO_QUORUM";
        } else if ((Boolean) m[3]
                ? BigDecimal.valueOf(t[0]).divide(BigDecimal.valueOf(cast), 4, RoundingMode.DOWN).compareTo(settings.specialResolution) >= 0
                : t[0] > t[1]) {
            status = "PASSED";
        } else {
            status = "REJECTED";
        }
        String note = null;
        if (status.equals("PASSED")) {
            try {
                note = execute(c, co, kind, (String) m[2], now, payouts);
            } catch (CompanyException e) {
                note = e.getMessage();
            }
            if (note != null) {
                status = "EXEC_FAILED";
            }
        }
        st.exec(c, "UPDATE " + meetings + " SET status = ?, yes = ?, no = ?" + (note == null ? "" : ", note = CONCAT(note, ' / ', ?)")
                + " WHERE id = ?", note == null ? new Object[] {status, t[0], t[1], id} : new Object[] {status, t[0], t[1], note, id});
        if (co != null) {
            String result = switch (status) {
                case "PASSED" -> "可決";
                case "REJECTED" -> "否決";
                case "NO_QUORUM" -> "不成立（投票が議決権の " + settings.meetingMinTurnout.multiply(new BigDecimal(100)).setScale(0, RoundingMode.DOWN) + "% に届かず）";
                case "EXEC_FAILED" -> "可決したが実行できず: " + note;
                default -> status;
            };
            st.news(c, co.id(), "MEETING", co.display() + " の株主総会 #" + id + "（" + kind.label + "）は " + result
                    + "（賛成 " + t[0] + " / 反対 " + t[1] + "）。", now);
        }
        return payouts;
    }

    /** 可決した議案を実行する。できなければ理由を返す。 */
    private String execute(Connection c, Company co, Kind kind, String payload, long now, List<Payout> payouts) throws SQLException {
        switch (kind) {
            case ELECT -> {
                UUID u = UUID.fromString(payload);
                if (gov.officerBanned(c, u, now)) {
                    return "選ばれた人は役員欠格中です";
                }
                Member m = st.member(c, co.id(), u);
                if (m == null) {
                    if (!st.tryJoinCount(c, u, settings.maxCompanies)) {
                        return "選ばれた人はすでに " + settings.maxCompanies + " 社に所属しています";
                    }
                    st.insertMember(c, co.id(), u, Rank.EMPLOYEE, now);
                    m = st.member(c, co.id(), u);
                }
                if (m.rank() != Rank.PRESIDENT) {
                    gov.transferPresident(c, co, m, now, "株主総会の選任");
                }
                return null;
            }
            case DISMISS -> {
                Member pres = null;
                Member next = null;
                for (Member m : st.members(c, co.id())) {
                    if (m.rank() == Rank.PRESIDENT) {
                        pres = m;
                    } else if (next == null && m.rank() != Rank.TRAINEE && !gov.officerBanned(c, m.uuid(), now)) {
                        next = m;
                    }
                }
                if (pres == null || next == null) {
                    return "次の社長になれる社員がいません";
                }
                gov.transferPresident(c, co, next, now, "株主総会の解任");
                st.setRank(c, co.id(), pres.uuid(), Rank.EMPLOYEE);
                return null;
            }
            case DISSOLVE -> {
                payouts.addAll(gov.liquidate(c, co, now, "株主総会の解散決議"));
                return null;
            }
            case AUTHORIZE -> {
                st.exec(c, "UPDATE " + st.companies + " SET shares_authorized = ? WHERE id = ?", Long.parseLong(payload), co.id());
                return null;
            }
            case REDUCE -> {
                BigDecimal a = new BigDecimal(payload);
                if (a.compareTo(co.capital()) > 0) {
                    return "資本金が足りません";
                }
                st.exec(c, "UPDATE " + st.companies + " SET capital = capital - ? WHERE id = ?", a, co.id());
                st.exec(c, "INSERT INTO " + st.ledger + " (company_id, at, actor_uuid, kind, amount, balance_after, memo) VALUES (?, ?, NULL, 'CAPITAL_REDUCTION', 0, ?, ?)",
                        co.id(), now, co.balance(), "減資 " + Money.format(a));
                return null;
            }
            case DISCOUNT_ISSUE -> {
                String[] p = payload.split("\\|");
                stocks.createIssueOffer(c, co, Holder.parse(p[0]), Long.parseLong(p[1]), new BigDecimal(p[2]), true, now);
                return null;
            }
            default -> {
                return "未対応の議案です";
            }
        }
    }

    private static String need(String[] a, int i, String usage) {
        if (a.length <= i) {
            throw new CompanyException("使い方: /company meeting propose " + usage);
        }
        return a[i];
    }
}
