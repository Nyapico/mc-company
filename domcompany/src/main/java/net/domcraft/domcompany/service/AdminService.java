package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.Locale;
import java.util.UUID;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.LedgerKind;
import net.domcraft.domcompany.storage.CompanyStorage;

/**
 * 運営の処分。すべて admin_log に残し、閲覧以外は官報に載せる。admin は console なら null。
 */
public final class AdminService {

    private final Settings settings;
    private final CompanyStorage st;
    private final GovernanceService gov;
    private final CompanyService companies;

    public AdminService(Settings settings, CompanyStorage st, GovernanceService gov, CompanyService companies) {
        this.settings = settings;
        this.st = st;
        this.gov = gov;
        this.companies = companies;
    }

    private Company byTag(Connection c, String tag) throws SQLException {
        Company co = st.companyByTag(c, tag.toUpperCase(Locale.ROOT));
        if (co == null) {
            throw new CompanyException("タグ " + tag + " の会社はありません。");
        }
        return st.company(c, co.id(), true);
    }

    public String warn(UUID admin, String tag, String reason, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = byTag(c, tag);
            st.adminLog(c, admin, co.id(), null, "WARN", reason, now);
            String text = "【処分】" + co.display() + " に警告しました。理由: " + reason;
            st.news(c, co.id(), "WARN", text, now);
            st.noticeAll(c, co.id(), text, now);
            return text;
        });
    }

    public String suspend(UUID admin, String tag, int days, String reason, long now) throws SQLException {
        if (days <= 0) {
            throw new CompanyException("日数は 1 以上にしてください。");
        }
        return st.db.tx(c -> {
            Company co = byTag(c, tag);
            long until = now + days * Settings.DAY;
            st.exec(c, "UPDATE " + st.companies + " SET suspended_until = ? WHERE id = ?", until, co.id());
            st.adminLog(c, admin, co.id(), null, "SUSPEND", days + "日: " + reason, now);
            String text = "【処分】" + co.display() + " を " + days + " 日間の業務停止としました（出金・招待・昇格・変更を停止）。理由: " + reason;
            st.news(c, co.id(), "SUSPEND", text, now);
            st.noticeAll(c, co.id(), text, now);
            return text;
        });
    }

    public String unsuspend(UUID admin, String tag, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = byTag(c, tag);
            st.exec(c, "UPDATE " + st.companies + " SET suspended_until = NULL WHERE id = ?", co.id());
            st.adminLog(c, admin, co.id(), null, "UNSUSPEND", null, now);
            String text = co.display() + " の業務停止を解除しました。";
            st.news(c, co.id(), "UNSUSPEND", text, now);
            st.noticeAll(c, co.id(), text, now);
            return text;
        });
    }

    /** field は name か tag。 */
    public String rename(UUID admin, String tag, String field, String value, String reason, long now) throws SQLException {
        boolean isTag = field.equalsIgnoreCase("tag") || field.equals("タグ");
        String v = isTag ? value.toUpperCase(Locale.ROOT) : value;
        return st.db.tx(c -> {
            Company co = byTag(c, tag);
            companies.validateNames(isTag ? v : co.tag(), isTag ? co.name() : v);
            try {
                st.exec(c, "UPDATE " + st.companies + " SET " + (isTag ? "tag" : "name") + " = ? WHERE id = ?", v, co.id());
            } catch (SQLIntegrityConstraintViolationException e) {
                throw new CompanyException("その" + (isTag ? "タグ" : "社名") + "はすでに使われています。");
            }
            st.adminLog(c, admin, co.id(), null, "RENAME", (isTag ? "tag " : "name ") + co.display() + " → " + v + ": " + reason, now);
            String text = "【処分】" + co.display() + " の" + (isTag ? "タグ" : "社名") + "を「" + v + "」に改めさせました。理由: " + reason;
            st.news(c, co.id(), "RENAME", text, now);
            st.noticeAll(c, co.id(), text, now);
            return text;
        });
    }

    public java.util.List<GovernanceService.Payout> dissolve(UUID admin, String tag, String reason, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = byTag(c, tag);
            st.adminLog(c, admin, co.id(), null, "DISSOLVE", reason, now);
            return gov.liquidate(c, co, now, "運営の解散命令: " + reason);
        });
    }

    /** 課徴金（会社）。残高が足りなければあるだけ取り、不足分を記録する。 */
    public String fineCompany(UUID admin, String tag, BigDecimal amount, String reason, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = byTag(c, tag);
            BigDecimal take = amount.min(co.balance());
            if (take.signum() > 0) {
                st.moveMoney(c, co, take.negate(), now, admin, LedgerKind.FINE, "課徴金: " + reason);
            }
            st.adminLog(c, admin, co.id(), null, "FINE", amount.toPlainString() + "（徴収 " + take.toPlainString() + "）: " + reason, now);
            String text = "【処分】" + co.display() + " に課徴金 " + Money.format(amount) + " を科しました"
                    + (take.compareTo(amount) < 0 ? "（残高不足で " + Money.format(take) + " を徴収）" : "") + "。理由: " + reason;
            st.news(c, co.id(), "FINE", text, now);
            st.noticeAll(c, co.id(), text, now);
            return text;
        });
    }

    /** 課徴金（個人）の記録。お金はメインスレッドで Vault から引く。 */
    public String finePlayer(UUID admin, UUID target, String name, BigDecimal taken, BigDecimal amount, String reason, long now)
            throws SQLException {
        return st.db.tx(c -> {
            st.adminLog(c, admin, null, target, "FINE", amount.toPlainString() + "（徴収 " + taken.toPlainString() + "）: " + reason, now);
            String text = "【処分】" + name + " に課徴金 " + Money.format(amount) + " を科しました"
                    + (taken.compareTo(amount) < 0 ? "（所持金不足で " + Money.format(taken) + " を徴収）" : "") + "。理由: " + reason;
            st.news(c, null, "FINE", text, now);
            st.notice(c, target, null, text, now);
            return text;
        });
    }

    /** 役員の欠格。いま役員なら外す（副社長→幹部、社長は次の人へ交代）。 */
    public String banOfficer(UUID admin, String name, int days, String reason, long now) throws SQLException {
        return st.db.tx(c -> {
            CompanyStorage.PlayerRow p = st.playerByName(c, name);
            if (p == null) {
                throw new CompanyException(name + " は見つかりません。");
            }
            long until = now + days * Settings.DAY;
            st.exec(c, "INSERT INTO " + st.prefix + "officer_bans (uuid, until, reason) VALUES (?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE until = VALUES(until), reason = VALUES(reason)", p.uuid(), until, reason);
            StringBuilder done = new StringBuilder();
            for (Company co : st.companiesOf(c, p.uuid())) {
                Company locked = st.company(c, co.id(), true);
                net.domcraft.domcompany.model.Member m = st.member(c, co.id(), p.uuid());
                if (m.rank() == net.domcraft.domcompany.model.Rank.VICE) {
                    st.setRank(c, co.id(), p.uuid(), net.domcraft.domcompany.model.Rank.EXECUTIVE);
                    done.append(" ").append(co.display()).append(" 副社長→幹部");
                } else if (m.rank() == net.domcraft.domcompany.model.Rank.PRESIDENT) {
                    net.domcraft.domcompany.model.Member next = null;
                    for (net.domcraft.domcompany.model.Member o : st.members(c, co.id())) {
                        if (o.rank() != net.domcraft.domcompany.model.Rank.PRESIDENT && o.rank() != net.domcraft.domcompany.model.Rank.TRAINEE
                                && next == null && !gov.officerBanned(c, o.uuid(), now)) {
                            next = o;
                        }
                    }
                    if (next != null) {
                        gov.transferPresident(c, locked, next, now, "運営の処分（役員の欠格）");
                        st.setRank(c, co.id(), p.uuid(), net.domcraft.domcompany.model.Rank.EXECUTIVE);
                        done.append(" ").append(co.display()).append(" 社長→幹部");
                    } else {
                        done.append(" ").append(co.display()).append(" は代わりがいないので社長のまま");
                    }
                }
            }
            st.adminLog(c, admin, null, p.uuid(), "BAN_OFFICER", days + "日: " + reason, now);
            String text = "【処分】" + p.name() + " を " + days + " 日間、会社の役員に就けない処分にしました。理由: " + reason;
            st.news(c, null, "BAN", text, now);
            st.notice(c, p.uuid(), null, text, now);
            return text + (done.length() > 0 ? " /" + done : "");
        });
    }

    public String unbanOfficer(UUID admin, String name, long now) throws SQLException {
        return st.db.tx(c -> {
            CompanyStorage.PlayerRow p = st.playerByName(c, name);
            if (p == null) {
                throw new CompanyException(name + " は見つかりません。");
            }
            st.exec(c, "DELETE FROM " + st.prefix + "officer_bans WHERE uuid = ?", p.uuid());
            st.adminLog(c, admin, null, p.uuid(), "UNBAN_OFFICER", null, now);
            return p.name() + " の役員欠格を解きました。";
        });
    }

    /** 猶予中の申請を差し止める（企業結合の差し止めなど）。 */
    public String block(UUID admin, long pendingId, String reason, long now) throws SQLException {
        return st.db.tx(c -> {
            net.domcraft.domcompany.model.PendingAction p = st.pending(c, pendingId, true);
            if (p == null || p.status() != net.domcraft.domcompany.model.PendingAction.Status.PENDING) {
                throw new CompanyException("猶予中の申請 #" + pendingId + " はありません。");
            }
            Company co = st.company(c, p.companyId(), false);
            st.resolvePending(c, pendingId, net.domcraft.domcompany.model.PendingAction.Status.CANCELLED, admin, "運営が差し止め: " + reason);
            st.adminLog(c, admin, co.id(), null, "BLOCK", "#" + pendingId + " " + p.kind().label() + ": " + reason, now);
            String text = "【処分】" + co.display() + " の申請 #" + pendingId + "（" + p.kind().label() + "）を差し止めました。理由: " + reason;
            st.news(c, co.id(), "BLOCK", text, now);
            st.noticeAll(c, co.id(), text, now);
            return text;
        });
    }

    /** 口座を直接直す。残高が負になる修正はできない。 */
    public String adjust(UUID admin, String tag, BigDecimal delta, String reason, long now) throws SQLException {
        return st.db.tx(c -> {
            Company co = byTag(c, tag);
            if (co.balance().add(delta).signum() < 0) {
                throw new CompanyException("残高が負になります（現在 " + Money.format(co.balance()) + "）。");
            }
            BigDecimal after = st.moveMoney(c, co, delta, now, admin, LedgerKind.ADMIN, reason);
            st.adminLog(c, admin, co.id(), null, "BALANCE", delta.toPlainString() + ": " + reason, now);
            return co.display() + " の残高を " + (delta.signum() >= 0 ? "+" : "") + Money.format(delta) + " しました（残高 " + Money.format(after) + "）。";
        });
    }
}
