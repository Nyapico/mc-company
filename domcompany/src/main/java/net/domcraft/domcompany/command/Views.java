package net.domcraft.domcompany.command;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.LedgerEntry;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.model.Rank;
import net.domcraft.domcompany.service.Money;
import net.domcraft.domcompany.storage.CompanyStorage;
import net.domcraft.domcompany.storage.CompanyStorage.RankSetting;

/** 会社情報などの表示文。プレイヤーにもコンソールにも同じものを出す。 */
public final class Views {

    /** 会社1社ぶんの表示に要るもの。非同期で読んでから組み立てる。 */
    public record Info(Company co, List<Member> members, Map<Rank, RankSetting> ranks, List<PendingAction> pending) {
    }

    private Views() {
    }

    public static Info load(Connection c, CompanyStorage st, Company co) throws SQLException {
        return new Info(co, st.members(c, co.id()), st.rankSettings(c, co.id()), st.pendingOf(c, co.id()));
    }

    public static String time(long millis, ZoneId zone) {
        return DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm").withZone(zone).format(Instant.ofEpochMilli(millis));
    }

    /** inside は社員（または運営）。口座・維持費・猶予中の申請は社員にだけ見せる。 */
    public static List<String> info(Info d, Settings s, boolean inside, long now) {
        Company co = d.co();
        List<String> out = new ArrayList<>();
        Settings.Level lv = s.level(co.level());
        out.add("§6━━ " + co.display() + " §7(" + co.type().label() + "・" + co.industry().label() + ")");
        String status = co.status().label() + (co.suspended(now) ? " §c(業務停止 " + time(co.suspendedUntil(), s.zone) + " まで)" : "");
        out.add("§7状態: §f" + status + "  §7Lv: §f" + co.level() + "  §7社員: §f" + d.members().size() + "/" + lv.memberCap() + "人");
        out.add("§7設立: §f" + time(co.createdAt(), s.zone));
        StringBuilder officers = new StringBuilder();
        for (Member m : d.members()) {
            if (m.rank().isOfficer()) {
                officers.append(officers.length() == 0 ? "" : "、").append(d.ranks().get(m.rank()).displayName())
                        .append(" ").append(m.name());
            }
        }
        out.add("§7役員: §f" + officers);
        if (!inside) {
            return out;
        }
        BigDecimal free = co.free(s.reserveRatio);
        out.add("§7残高: §a" + Money.format(co.balance()) + " §7(自由に使える額 " + Money.format(free)
                + "・資本金 " + Money.format(co.capital()) + ")");
        out.add("§7業種: §f" + co.industry().label() + " §7（" + co.industry().summary() + "）");
        out.add("§7維持費: §f週 " + Money.format(s.weeklyFee(co.level(), co.industry())) + " §7次回 " + time(co.nextFeeAt(), s.zone)
                + (co.unpaidCount() > 0 ? " §c未払い " + co.unpaidCount() + " 回" : ""));
        if (co.actingUuid() != null) {
            for (Member m : d.members()) {
                if (m.uuid().equals(co.actingUuid())) {
                    out.add("§e社長代行: " + m.name() + "（社長が長くログインしていないため）");
                }
            }
        }
        StringBuilder ms = new StringBuilder();
        for (Member m : d.members()) {
            ms.append(ms.length() == 0 ? "" : "§7, ").append("§f").append(m.name()).append("§7(")
                    .append(d.ranks().get(m.rank()).displayName()).append(")");
        }
        out.add("§7社員: " + ms);
        for (PendingAction p : d.pending()) {
            out.add("§e猶予中 #" + p.id() + " " + p.kind().label() + " §7→ " + time(p.executeAt(), s.zone)
                    + " に実行（取消: /company cancel " + p.id() + "）");
        }
        return out;
    }

    public static String ledgerLine(LedgerEntry e, ZoneId zone) {
        String sign = e.amount().signum() >= 0 ? "§a+" : "§c";
        return "§7" + time(e.at(), zone) + " §f" + e.kind().label() + " " + sign + Money.format(e.amount())
                + " §7→ " + Money.format(e.balanceAfter())
                + (e.actorName() != null ? " §7" + e.actorName() : "")
                + (e.memo() != null && !e.memo().isEmpty() ? " §8「" + e.memo() + "」" : "");
    }
}
