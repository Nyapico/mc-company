package net.domcraft.domcompany.command;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.service.CompanyException;
import net.domcraft.domcompany.service.LandWorld;
import net.domcraft.domcompany.service.Money;
import org.bukkit.entity.Player;

/**
 * /company land — 会社の土地（Main の Towny の区画を町が会社に週の地代で貸す）。
 *
 * <p>町長の操作（offer / withdraw / notice / town）と区画の確認（info）は Towny のある台でだけできる。
 * 会社の操作（list / rent / mine / cancel）はどの台でもよい。
 */
public final class LandCommands implements CompanyCommand.SubHandler {

    private final DomCompanyPlugin plugin;

    public LandCommands(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean handle(Player p, String sub, String[] a) {
        if (!sub.equals("land") && !sub.equals("土地")) {
            return false;
        }
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        String mode = a.length == 0 ? "help" : a[0].toLowerCase(Locale.ROOT);
        switch (mode) {
            case "list" -> plugin.async(p, () -> plugin.land().market(Args.page(a, 1)), l -> Args.send(p, l));
            case "mine" -> plugin.async(p, () -> plugin.land().mine(u, Args.opt(a, 1)), l -> Args.send(p, l));
            case "rent" -> {
                // 借りるのは Towny のある台で。区画がいまも出した町の持ち物で、住民の私有になっていないことを確かめてから
                // 借り、すぐにこの台の守りの写しを読み直す（別の台で借りると、Main が読み直すまで守りが効かない）
                LandWorld w = world();
                long id = Args.id(Args.need(a, 1, "/company land rent <番号> [タグ]"));
                String tag = Args.opt(a, 2);
                plugin.async(p, () -> plugin.land().offeredPlace(id), place -> {
                    if (place == null) {
                        throw new CompanyException("借りられる区画ではありません（#" + id + "）。/company land list");
                    }
                    org.bukkit.World bw = org.bukkit.Bukkit.getWorld((String) place[0]);
                    if (bw == null) {
                        throw new CompanyException("この区画のワールドはこの台にありません。");
                    }
                    String town = w.townAt((String) place[0], (Integer) place[1], (Integer) place[2]);
                    LandWorld.Plot plot = w.plotAt(new org.bukkit.Location(bw, (Integer) place[1] * 16 + 8, 64, (Integer) place[2] * 16 + 8));
                    if (town == null || !town.equals(place[3]) || plot == null || !plot.townOwned()) {
                        throw new CompanyException("この区画は、出したときの町の持ち物ではなくなっています。町長に確かめてください。");
                    }
                    plugin.async(p, () -> {
                        String m = plugin.land().rent(u, tag, id, System.currentTimeMillis());
                        plugin.refreshLand();
                        return m;
                    }, m -> {
                        plugin.msg(p, m);
                        plugin.deliverNotices();
                    });
                });
            }
            case "cancel" -> {
                long id = Args.id(Args.need(a, 1, "/company land cancel <番号> [タグ]"));
                plugin.async(p, () -> plugin.land().cancelByCompany(u, Args.opt(a, 2), id, now), m -> {
                    plugin.msg(p, m);
                    plugin.runAsync(plugin::refreshLand);
                    plugin.deliverNotices();
                });
            }
            case "offer" -> {
                LandWorld w = world();
                BigDecimal rent = Money.parse(Args.need(a, 1, "/company land offer <週の地代>（貸したい区画の上で）"));
                LandWorld.Plot plot = w.plotAt(p.getLocation());
                if (plot == null) {
                    throw new CompanyException("ここは町の区画ではありません。");
                }
                if (!plot.townUuid().equals(w.mayorTown(u))) {
                    throw new CompanyException("区画を出せるのは、その町の町長だけです。");
                }
                if (!plot.townOwned()) {
                    throw new CompanyException("住民の私有の区画は出せません。町が持っている区画だけです。");
                }
                plugin.async(p, () -> {
                    long id = plugin.land().offer(u, plot.townUuid(), plot.townName(), plot.world(), plot.x(), plot.z(), rent, now);
                    plugin.refreshLand();
                    return id;
                }, id -> plugin.msg(p, "この区画を土地 #" + id + " として、週 " + Money.format(rent) + " で出しました"
                                + "（会社が借りると、地代の " + pct() + "% が町の口座に入ります）。下げる: /company land withdraw " + id));
            }
            case "withdraw", "notice" -> {
                LandWorld w = world();
                long id = Args.id(Args.need(a, 1, "/company land " + mode + " <番号>"));
                String town = w.mayorTown(u);
                if (town == null) {
                    throw new CompanyException("町長だけができる操作です。");
                }
                plugin.async(p, () -> mode.equals("withdraw") ? plugin.land().withdraw(town, id) : plugin.land().noticeByTown(town, id, now), m -> {
                    plugin.msg(p, m);
                    plugin.runAsync(plugin::refreshLand);
                    plugin.deliverNotices();
                });
            }
            case "town" -> {
                String town = world().mayorTown(u);
                if (town == null) {
                    throw new CompanyException("町長だけが見られます。");
                }
                plugin.async(p, () -> plugin.land().townLines(town), l -> Args.send(p, l));
            }
            case "info" -> {
                LandWorld.Plot plot = world().plotAt(p.getLocation());
                if (plot == null) {
                    throw new CompanyException("ここは町の区画ではありません。");
                }
                plugin.async(p, () -> plugin.land().describe(plot.world(), plot.x(), plot.z()), s ->
                        plugin.msg(p, s == null ? "町 " + plot.townName() + " の区画です。会社には貸し出されていません。" : s));
            }
            default -> {
                plugin.msg(p, "会社の土地（町の区画を週の地代で借りる。借りた区画は社員だけが使える）");
                p.sendMessage("§f/company land list §7借りられる区画   rent <番号> §7借りる（社長・副社長・Main で）");
                p.sendMessage("§f/company land mine §7会社の土地   cancel <番号> §7解約（前払いの分まで使える）");
                p.sendMessage("§f/company land info §7いる区画の契約を見る");
                p.sendMessage("§e町長: §f/company land offer <週の地代> §7いる区画を出す   withdraw <番号> §7下げる");
                p.sendMessage("§f/company land notice <番号> §7解約の予告（" + (plugin.settings().landNoticeMillis / net.domcraft.domcompany.Settings.DAY)
                        + " 日後に終わる）   town §7町が出している区画");
            }
        }
        return true;
    }

    private LandWorld world() {
        LandWorld w = plugin.landWorld();
        if (w == null) {
            throw new CompanyException("この操作は Towny のある台（Main）でだけできます。");
        }
        return w;
    }

    private String pct() {
        return BigDecimal.ONE.subtract(plugin.settings().landFeeRate).movePointRight(2).stripTrailingZeros().toPlainString();
    }
}
