package net.domcraft.domcompany.command;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.model.Industry;
import net.domcraft.domcompany.service.CompanyException;
import net.domcraft.domcompany.service.MeetingService;
import net.domcraft.domcompany.service.Money;
import net.domcraft.domcompany.service.StockService;
import org.bukkit.entity.Player;

/** 第3段のサブコマンド: stock / meeting / group / subsidiary / fund。-c を付けると「会社として」。 */
public final class StockCommands implements CompanyCommand.SubHandler {

    private final DomCompanyPlugin plugin;

    public StockCommands(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean handle(Player p, String sub, String[] raw) {
        if (!plugin.settings().stockEnabled && List.of("stock", "株", "meeting", "総会", "group", "グループ",
                "subsidiary", "子会社", "fund", "送金").contains(sub)) {
            plugin.msg(p, "株の機能は現在使えません。");
            return true;
        }
        boolean asCo = Args.asCompany(raw);
        String[] a = Args.strip(raw);
        switch (sub) {
            case "stock", "株" -> stock(p, a, asCo);
            case "meeting", "総会" -> meeting(p, a, asCo);
            case "group", "グループ" -> plugin.async(p, () -> plugin.group().tree(p.getUniqueId(), Args.opt(a, 0)), l -> Args.send(p, l));
            case "subsidiary", "子会社" -> {
                String usage = "/company subsidiary create <業種> <タグ> <社名> [社長の名前]";
                if (a.length < 4 || !a[0].equalsIgnoreCase("create")) {
                    throw new CompanyException("使い方: " + usage + "（設立費 " + Money.format(plugin.settings().corpCost)
                            + " は会社口座から。全株を親会社が持つ法人になります）");
                }
                Industry ind = plugin.companies().parseIndustry(a[1]);
                String tag = a[2].toUpperCase(Locale.ROOT);
                String name = a[3];
                String pres = Args.opt(a, 4);
                UUID u = p.getUniqueId();
                plugin.async(p, () -> plugin.group().requestCreate(u, null, ind, tag, name, pres, System.currentTimeMillis()), id -> {
                    plugin.msg(p, "§e子会社の設立を申請しました（#" + id + "）。24時間後に設立されます。");
                    plugin.deliverNotices();
                });
            }
            case "fund", "送金" -> {
                String usage = "/company fund <送り先のタグ> <金額>（完全子会社との間だけ）";
                String to = Args.need(a, 0, usage);
                BigDecimal amount = Money.parse(Args.need(a, 1, usage));
                UUID u = p.getUniqueId();
                plugin.async(p, () -> plugin.group().transfer(u, null, to, amount, System.currentTimeMillis()), m -> {
                    plugin.msg(p, m);
                    plugin.deliverNotices();
                });
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private void stock(Player p, String[] a, boolean asCo) {
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        String mode = a.length == 0 ? "info" : a[0].toLowerCase(Locale.ROOT);
        StockService s = plugin.stocks();
        switch (mode) {
            case "info" -> plugin.async(p, () -> s.info(u, Args.opt(a, 1)), l -> Args.send(p, l));
            case "mine" -> plugin.async(p, () -> s.portfolio(u, asCo), l -> Args.send(p, l));
            case "offers" -> plugin.async(p, () -> s.offers(u, asCo), l -> Args.send(p, l));
            case "sell" -> {
                String usage = "/company stock sell <会社のタグ> <相手の名前|company:タグ> <株数> <代金の合計> [-c]";
                String tag = Args.need(a, 1, usage);
                String buyer = Args.need(a, 2, usage);
                long amount = Args.longValue(Args.need(a, 3, usage));
                BigDecimal price = Money.parse(Args.need(a, 4, usage));
                plugin.async(p, () -> s.offer(u, asCo, tag, buyer, amount, price, now), id -> {
                    plugin.msg(p, "売りの申し込みを出しました（#" + id + "）。株は申し込みの間預かります。取り下げ: /company stock cancel " + id);
                    plugin.deliverNotices();
                });
            }
            case "accept" -> {
                long id = Args.id(Args.need(a, 1, "/company stock accept <番号> [-c]"));
                if (asCo) {
                    plugin.async(p, () -> s.accept(u, true, id, BigDecimal.ZERO, now), m -> {
                        plugin.msg(p, m);
                        plugin.deliverNotices();
                    });
                    return;
                }
                plugin.async(p, () -> s.viewOffer(id), o -> plugin.charge(p, o.price(), () -> s.accept(u, false, id, o.price(), now), m -> {
                    plugin.msg(p, m);
                    plugin.deliverNotices();
                }));
            }
            case "approve", "reject" -> {
                long id = Args.id(Args.need(a, 1, "/company stock " + mode + " <番号>"));
                plugin.async(p, () -> s.decide(u, id, mode.equals("approve"), now), payouts -> {
                    plugin.msg(p, "申し込み #" + id + " を" + (mode.equals("approve") ? "承認" : "拒否") + "しました。");
                    plugin.pay(payouts);
                    plugin.deliverNotices();
                });
            }
            case "cancel" -> {
                long id = Args.id(Args.need(a, 1, "/company stock cancel <番号> [-c]"));
                plugin.async(p, () -> s.cancel(u, asCo, id, now), payouts -> {
                    plugin.msg(p, "申し込み #" + id + " を取り下げました。");
                    plugin.pay(payouts);
                    plugin.deliverNotices();
                });
            }
            case "dividend", "配当" -> {
                BigDecimal total = Money.parse(Args.need(a, 1, "/company stock dividend <配当の合計>"));
                plugin.async(p, () -> s.declareDividend(u, null, total, now), id -> {
                    plugin.msg(p, "§e配当を申請しました（#" + id + "）。24時間後、その時点の株主に株数で配られます。");
                    plugin.deliverNotices();
                });
            }
            case "issue", "増資" -> {
                String usage = "/company stock issue <相手の名前|company:タグ> <株数> <1株の値段>";
                String target = Args.need(a, 1, usage);
                long n = Args.longValue(Args.need(a, 2, usage));
                BigDecimal price = Money.parse(Args.need(a, 3, usage));
                plugin.async(p, () -> s.requestIssue(u, null, target, n, price, now), id -> {
                    plugin.msg(p, "§e新株発行を申請しました（#" + id + "）。24時間後に相手へ割り当ての申し込みが届きます。");
                    plugin.deliverNotices();
                });
            }
            case "split", "分割" -> {
                int ratio = Args.integer(Args.need(a, 1, "/company stock split <倍率 2〜10>"));
                plugin.async(p, () -> s.requestSplit(u, null, ratio, now), id -> plugin.msg(p, "§e株式分割を申請しました（#" + id + "）。"));
            }
            case "retire", "消却" -> {
                long n = Args.longValue(Args.need(a, 1, "/company stock retire <株数>"));
                plugin.async(p, () -> s.retire(u, null, n), m -> plugin.msg(p, m));
            }
            case "help" -> {
                plugin.msg(p, "株（法人だけ）。-c を付けると「会社として」操作します");
                for (String l : List.of(
                        "/company stock [info] [タグ] §7株の情報（株価・配当・株主）",
                        "/company stock mine [-c] §7持ち株   /company stock offers [-c] §7申し込みの一覧",
                        "§e非上場の株の売買（譲渡には発行会社の承認が要る）",
                        "/company stock sell <タグ> <相手|company:タグ> <株数> <代金> [-c] §7売りの申し込み",
                        "/company stock accept <番号> [-c] §7買う（代金を預ける）   cancel <番号> §7取り下げ",
                        "/company stock approve|reject <番号> §7（発行会社の社長・副社長）譲渡を認める",
                        "§e会社の操作（社長・副社長。24時間の猶予つき）",
                        "/company stock dividend <合計> §7配当   issue <相手> <株数> <1株の値段> §7新株発行",
                        "/company stock split <倍率> §7株式分割   retire <株数> §7自己株式の消却",
                        "§7上場した会社の株は取引所で: /company market")) {
                    p.sendMessage("§f" + l);
                }
            }
            // /company stock <タグ> は、その会社の株の情報
            default -> plugin.async(p, () -> s.info(u, a[0]), l -> Args.send(p, l));
        }
    }

    private void meeting(Player p, String[] a, boolean asCo) {
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        String mode = a.length == 0 ? "list" : a[0].toLowerCase(Locale.ROOT);
        MeetingService m = plugin.meetings();
        switch (mode) {
            case "list" -> plugin.async(p, () -> m.list(u, Args.opt(a, 1)), l -> Args.send(p, l));
            case "propose" -> {
                String usage = "/company meeting propose <会社のタグ> <議案> [引数]";
                String tag = Args.need(a, 1, usage);
                MeetingService.Kind kind = MeetingService.parseKind(Args.need(a, 2, usage));
                String[] rest = Arrays.copyOfRange(a, 3, a.length);
                plugin.async(p, () -> m.propose(u, tag, kind, rest, now), id -> {
                    plugin.msg(p, "§e株主総会 #" + id + " を始めました。株主に投票を呼びかけています。");
                    plugin.deliverNotices();
                });
            }
            case "vote" -> {
                String usage = "/company meeting vote <番号> <yes|no> [-c]";
                long id = Args.id(Args.need(a, 1, usage));
                String v = Args.need(a, 2, usage).toLowerCase(Locale.ROOT);
                boolean yes = v.equals("yes") || v.equals("賛成") || v.equals("y");
                if (!yes && !(v.equals("no") || v.equals("反対") || v.equals("n"))) {
                    throw new CompanyException(usage);
                }
                plugin.async(p, () -> m.vote(u, asCo, id, yes, now), msg -> plugin.msg(p, msg));
            }
            default -> {
                plugin.msg(p, "株主総会");
                for (String l : List.of(
                        "/company meeting [list] [タグ] §7総会の一覧と結果",
                        "/company meeting propose <タグ> <議案> §7議案を出す（役員か 3% 以上の株主）",
                        "  §7elect <名前> 社長の選任 / dismiss 社長の解任（普通決議・過半数）",
                        "  §7dissolve 解散 / authorize <株数> 上限の変更 / reduce <金額> 減資 / discountissue <相手> <株数> <値段>（特別決議・2/3）",
                        "/company meeting vote <番号> yes|no [-c] §7投票（議案が出た時点の株主・1株1票）",
                        "§7投票期間 48時間。投票が議決権の 1/3 に届かないと不成立")) {
                    p.sendMessage("§f" + l);
                }
            }
        }
    }
}
