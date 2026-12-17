package net.domcraft.domcompany.command;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.SelfTest;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.LedgerEntry;
import net.domcraft.domcompany.service.CompanyException;
import net.domcraft.domcompany.service.Money;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

/** /companyadmin（運営用）。処分はすべて admin_log に残り、閲覧以外は官報に載る。 */
public final class CompanyAdminCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBS = List.of("help", "list", "info", "log", "warn", "suspend", "unsuspend",
            "rename", "dissolve", "balance", "fine", "banofficer", "unbanofficer", "block", "listing", "delist",
            "forcesell", "alts", "washtrades", "selftest", "reload");

    private final DomCompanyPlugin plugin;

    public CompanyAdminCommand(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("domcompany.admin")) {
            plugin.error(sender, "権限がありません。");
            return true;
        }
        try {
            dispatch(sender, args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT),
                    args.length == 0 ? new String[0] : Arrays.copyOfRange(args, 1, args.length));
        } catch (CompanyException e) {
            plugin.error(sender, e.getMessage());
        }
        return true;
    }

    private void dispatch(CommandSender s, String sub, String[] a) {
        if (!plugin.settings().stockEnabled && List.of("listing", "delist", "forcesell", "washtrades").contains(sub)) {
            plugin.msg(s, "株の機能は現在使えません。");
            return;
        }
        UUID admin = s instanceof Player p ? p.getUniqueId() : null;
        long now = System.currentTimeMillis();
        switch (sub) {
            case "list" -> plugin.async(s, () -> plugin.storage().db.read(c -> {
                List<String> out = new ArrayList<>();
                out.add("全社（解散済みを除く）");
                for (Company co : plugin.storage().activeCompanies(c, 0, 1000)) {
                    out.add("§f" + co.display() + " §7#" + co.id() + " " + co.type().label() + "・" + co.industry().label()
                            + "・Lv" + co.level() + "・" + co.status().label() + (co.suspended(now) ? "・業務停止" : "")
                            + "・残高 " + Money.format(co.balance()));
                }
                return out;
            }), lines -> send(s, lines));
            case "info" -> {
                String tag = need(a, 0, "/companyadmin info <タグ>");
                plugin.async(s, () -> plugin.storage().db.read(c -> {
                    Company co = byTag(c, tag);
                    return Views.info(Views.load(c, plugin.storage(), co), plugin.settings(), true, now);
                }), lines -> send(s, lines));
            }
            case "log" -> {
                String tag = need(a, 0, "/companyadmin log <タグ> [ページ]");
                int page = a.length > 1 ? Math.max(1, parseInt(a[1])) : 1;
                plugin.async(s, () -> plugin.storage().db.read(c -> {
                    Company co = byTag(c, tag);
                    List<String> out = new ArrayList<>();
                    out.add(co.display() + " の台帳（" + page + " ページ目）");
                    for (LedgerEntry e : plugin.storage().ledger(c, co.id(), (page - 1) * 15, 15)) {
                        out.add(Views.ledgerLine(e, plugin.settings().zone));
                    }
                    return out;
                }), lines -> send(s, lines));
            }
            case "warn" -> {
                String tag = need(a, 0, "/companyadmin warn <タグ> <理由>");
                String reason = reason(a, 1);
                plugin.async(s, () -> plugin.admin().warn(admin, tag, reason, now), msg -> done(s, msg));
            }
            case "suspend" -> {
                String tag = need(a, 0, "/companyadmin suspend <タグ> <日数> <理由>");
                int days = parseInt(need(a, 1, "/companyadmin suspend <タグ> <日数> <理由>"));
                String reason = reason(a, 2);
                plugin.async(s, () -> plugin.admin().suspend(admin, tag, days, reason, now), msg -> done(s, msg));
            }
            case "unsuspend" -> {
                String tag = need(a, 0, "/companyadmin unsuspend <タグ>");
                plugin.async(s, () -> plugin.admin().unsuspend(admin, tag, now), msg -> done(s, msg));
            }
            case "rename" -> {
                String usage = "/companyadmin rename <タグ> <name|tag> <新しい値> <理由>";
                String tag = need(a, 0, usage);
                String field = need(a, 1, usage);
                String value = need(a, 2, usage);
                String reason = reason(a, 3);
                plugin.async(s, () -> plugin.admin().rename(admin, tag, field, value, reason, now), msg -> done(s, msg));
            }
            case "dissolve" -> {
                String tag = need(a, 0, "/companyadmin dissolve <タグ> <理由>");
                String reason = reason(a, 1);
                plugin.async(s, () -> plugin.admin().dissolve(admin, tag, reason, now), payouts -> {
                    plugin.msg(s, tag + " を清算しました。");
                    plugin.pay(payouts);
                    plugin.deliverNotices();
                });
            }
            case "balance" -> {
                String usage = "/companyadmin balance <タグ> <+金額|-金額> <理由>";
                String tag = need(a, 0, usage);
                String raw = need(a, 1, usage);
                boolean minus = raw.startsWith("-");
                BigDecimal amount = Money.parse(raw.replaceFirst("^[+-]", ""));
                BigDecimal delta = minus ? amount.negate() : amount;
                String reason = reason(a, 2);
                plugin.async(s, () -> plugin.admin().adjust(admin, tag, delta, reason, now), msg -> done(s, msg));
            }
            case "fine" -> {
                String usage = "/companyadmin fine <タグ|player:名前> <金額> <理由>";
                String target = need(a, 0, usage);
                BigDecimal amount = Money.parse(need(a, 1, usage));
                String reason = reason(a, 2);
                if (target.toLowerCase(Locale.ROOT).startsWith("player:")) {
                    String name = target.substring(7);
                    plugin.async(s, () -> plugin.storage().db.read(c -> plugin.storage().playerByName(c, name)), row -> {
                        if (row == null) {
                            plugin.error(s, name + " は見つかりません。");
                            return;
                        }
                        if (plugin.getServer().getPlayer(row.uuid()) == null) {
                            boolean elsewhere;
                            try {
                                elsewhere = plugin.ops().onlineElsewhere(row.uuid());
                            } catch (java.sql.SQLException ex) {
                                elsewhere = true;
                            }
                            if (elsewhere) {
                                plugin.error(s, name + " は別の台にいます。所持金がぶつかるので、その台で実行してください。");
                                return;
                            }
                        }
                        org.bukkit.OfflinePlayer op = plugin.getServer().getOfflinePlayer(row.uuid());
                        BigDecimal bal = BigDecimal.valueOf(plugin.economy().balance(op)).setScale(2, java.math.RoundingMode.DOWN);
                        BigDecimal take = amount.min(bal.max(BigDecimal.ZERO));
                        if (take.signum() > 0 && !plugin.economy().withdraw(op, take.doubleValue())) {
                            plugin.error(s, "所持金から引けませんでした。");
                            return;
                        }
                        plugin.async(s, () -> plugin.admin().finePlayer(admin, row.uuid(), row.name(), take, amount, reason, now),
                                msg -> done(s, msg));
                    });
                } else {
                    plugin.async(s, () -> plugin.admin().fineCompany(admin, target, amount, reason, now), msg -> done(s, msg));
                }
            }
            case "banofficer" -> {
                String usage = "/companyadmin banofficer <名前> <日数> <理由>";
                String name = need(a, 0, usage);
                int days = parseInt(need(a, 1, usage));
                String reason = reason(a, 2);
                plugin.async(s, () -> plugin.admin().banOfficer(admin, name, days, reason, now), msg -> done(s, msg));
            }
            case "unbanofficer" -> {
                String name = need(a, 0, "/companyadmin unbanofficer <名前>");
                plugin.async(s, () -> plugin.admin().unbanOfficer(admin, name, now), msg -> done(s, msg));
            }
            case "block" -> {
                String usage = "/companyadmin block <申請の番号> <理由>";
                long id = Long.parseLong(need(a, 0, usage).replace("#", ""));
                String reason = reason(a, 1);
                plugin.async(s, () -> plugin.admin().block(admin, id, reason, now), msg -> done(s, msg));
            }
            case "listing" -> {
                String usage = "/companyadmin listing <approve|reject> <タグ> [基準値|理由]";
                String mode = need(a, 0, usage).toLowerCase(Locale.ROOT);
                String tag = need(a, 1, usage);
                boolean approve = mode.equals("approve");
                BigDecimal base = approve && a.length > 2 ? Money.parse(a[2]) : null;
                String reason = !approve && a.length > 2 ? String.join(" ", Arrays.copyOfRange(a, 2, a.length)) : null;
                plugin.async(s, () -> plugin.market().decideListing(admin, tag, approve, base, reason, now), msg -> done(s, msg));
            }
            case "delist" -> {
                String tag = need(a, 0, "/companyadmin delist <タグ> <理由>");
                String reason = reason(a, 1);
                plugin.async(s, () -> plugin.market().delist(admin, tag, reason, now), payouts -> {
                    plugin.pay(payouts);
                    done(s, tag + " を上場廃止にしました。");
                });
            }
            case "forcesell" -> {
                String usage = "/companyadmin forcesell <タグ> <名前|company:タグ> <株数> <理由>";
                String tag = need(a, 0, usage);
                String who = need(a, 1, usage);
                long qty = Long.parseLong(need(a, 2, usage));
                String reason = reason(a, 3);
                plugin.async(s, () -> plugin.market().forceSell(admin, tag, who, qty, reason, now), r -> {
                    plugin.pay(r.payouts());
                    done(s, "売却命令: " + r.filled() + " 株がその場で約定しました。残りは今日の値幅の下限で売りに出ています（注文 #" + r.orderId() + "）。");
                });
            }
            case "alts" -> {
                String tag = need(a, 0, "/companyadmin alts <タグ>");
                plugin.async(s, () -> plugin.ops().alts(tag), lines -> send(s, lines));
            }
            case "washtrades" -> {
                String tag = need(a, 0, "/companyadmin washtrades <タグ> [日数]");
                int days = a.length > 1 ? parseInt(a[1]) : 30;
                plugin.async(s, () -> plugin.ops().washTrades(tag, days, now), lines -> send(s, lines));
            }
            case "selftest" -> {
                plugin.msg(s, "自己試験を始めます（試験用の表で行い、終わったら消します）。");
                plugin.runAsync(() -> {
                    List<String> lines = new SelfTest(plugin).run();
                    plugin.getServer().getScheduler().runTask(plugin, () -> send(s, lines));
                });
            }
            case "reload" -> plugin.async(s, () -> {
                plugin.reloadAll();
                return null;
            }, v -> plugin.msg(s, "設定を読み直しました。"));
            default -> {
                plugin.msg(s, "運営用コマンド");
                for (String l : List.of(
                        "/companyadmin list | info <タグ> | log <タグ> [ページ]",
                        "/companyadmin warn <タグ> <理由> §7警告（官報）",
                        "/companyadmin suspend <タグ> <日数> <理由> §7業務停止   unsuspend <タグ>",
                        "/companyadmin rename <タグ> <name|tag> <新しい値> <理由> §7改名命令",
                        "/companyadmin dissolve <タグ> <理由> §7解散命令（清算・残高は社長へ）",
                        "/companyadmin balance <タグ> <+金額|-金額> <理由> §7口座の修正",
                        "/companyadmin fine <タグ|player:名前> <金額> <理由> §7課徴金",
                        "/companyadmin banofficer <名前> <日数> <理由> §7役員の欠格   unbanofficer <名前>",
                        "/companyadmin block <申請の番号> <理由> §7猶予中の申請を差し止める（企業結合など）",
                        "/companyadmin listing <approve|reject> <タグ> [理由] §7上場の審査   delist <タグ> <理由> §7上場廃止",
                        "/companyadmin forcesell <タグ> <名前|company:タグ> <株数> <理由> §7売却命令（取引所で成行売り）",
                        "/companyadmin alts <タグ> §7同じ IP の社員（名義貸しの疑い）   washtrades <タグ> [日数] §7同じ IP どうしの売買",
                        "/companyadmin selftest | reload")) {
                    s.sendMessage("§f" + l);
                }
            }
        }
    }

    private Company byTag(java.sql.Connection c, String tag) throws java.sql.SQLException {
        Company co = plugin.storage().companyByTag(c, tag.toUpperCase(Locale.ROOT));
        if (co == null) {
            throw new CompanyException("タグ " + tag + " の会社はありません。");
        }
        return co;
    }

    private void done(CommandSender s, String msg) {
        plugin.msg(s, msg);
        plugin.deliverNotices();
    }

    private void send(CommandSender s, List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            s.sendMessage(i == 0 ? DomCompanyPlugin.PREFIX + lines.get(i) : lines.get(i));
        }
    }

    private static String need(String[] a, int i, String usage) {
        if (a.length <= i || a[i].isBlank()) {
            throw new CompanyException("使い方: " + usage);
        }
        return a[i];
    }

    private static String reason(String[] a, int from) {
        if (a.length <= from) {
            throw new CompanyException("理由を書いてください（官報と記録に残ります）。");
        }
        return String.join(" ", Arrays.copyOfRange(a, from, a.length));
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new CompanyException("数字が読めません: " + s);
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> out = new ArrayList<>();
            for (String s : SUBS) {
                if (!plugin.settings().stockEnabled && List.of("listing", "delist", "forcesell", "washtrades").contains(s)) {
                    continue;
                }
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    out.add(s);
                }
            }
            return out;
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("rename")) {
            return List.of("name", "tag");
        }
        return List.of();
    }
}
