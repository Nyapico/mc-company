package net.domcraft.domcompany.command;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.service.CompanyException;
import net.domcraft.domcompany.service.MarketService;
import net.domcraft.domcompany.service.Money;
import net.domcraft.domcompany.loan.RepayMode;
import org.bukkit.entity.Player;

/** 第4段のサブコマンド: market / tob / report / bankrate / deposit / loan / credit。 */
public final class MarketCommands implements CompanyCommand.SubHandler {

    private final DomCompanyPlugin plugin;

    public MarketCommands(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean handle(Player p, String sub, String[] raw) {
        if (!plugin.settings().stockEnabled && List.of("market", "取引所", "tob", "report", "決算", "offering").contains(sub)) {
            plugin.msg(p, "株の機能は現在使えません。");
            return true;
        }
        boolean asCo = Args.asCompany(raw);
        String[] a = Args.strip(raw);
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        switch (sub) {
            case "market", "取引所" -> market(p, a, asCo);
            case "tob" -> tob(p, a, asCo);
            case "report", "決算" -> plugin.async(p, () -> plugin.market().reportLines(u, Args.opt(a, 0)), l -> Args.send(p, l));
            case "bankrate", "利率" -> {
                BigDecimal r = rate(Args.need(a, 0, "/company bankrate <週の利率%>"));
                plugin.async(p, () -> plugin.finance().setRate(u, null, r, now), m -> plugin.msg(p, m));
            }
            case "deposit", "預金" -> deposit(p, a);
            case "loan", "貸付" -> loan(p, a, asCo);
            case "credit", "信用" -> plugin.async(p, () -> plugin.finance().credit(a.length == 0 ? p.getName() : a[0]), l -> Args.send(p, l));
            default -> {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ 取引所

    private void market(Player p, String[] a, boolean asCo) {
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        MarketService m = plugin.market();
        String mode = a.length == 0 ? "list" : a[0].toLowerCase(Locale.ROOT);
        switch (mode) {
            case "list" -> plugin.async(p, () -> m.board(u, null, now), l -> Args.send(p, l));
            case "buy", "sell" -> {
                String usage = "/company market " + mode + " <タグ> <株数> <1株の値段|market> [-c]";
                String tag = Args.need(a, 1, usage);
                long qty = Args.longValue(Args.need(a, 2, usage));
                String px = Args.need(a, 3, usage);
                BigDecimal limit = px.equalsIgnoreCase("market") || px.equals("成行") ? null : Money.parse(px);
                boolean buy = mode.equals("buy");
                if (buy && !asCo) {
                    plugin.async(p, () -> m.buyEscrow(tag, qty, limit, now), escrow -> plugin.charge(p, escrow,
                            () -> m.place(u, false, tag, true, qty, limit, escrow, now), r -> placed(p, r)));
                } else {
                    plugin.async(p, () -> m.place(u, asCo, tag, buy, qty, limit, BigDecimal.ZERO, now), r -> placed(p, r));
                }
            }
            case "orders" -> plugin.async(p, () -> m.myOrders(u, asCo), l -> Args.send(p, l));
            case "cancel" -> {
                long id = Args.id(Args.need(a, 1, "/company market cancel <注文の番号> [-c]"));
                plugin.async(p, () -> m.cancel(u, asCo, id, now), payouts -> {
                    plugin.msg(p, "注文 #" + id + " を取り消しました。");
                    plugin.pay(payouts);
                });
            }
            case "apply" -> plugin.async(p, () -> m.applyListing(u, null, now), msg -> {
                plugin.msg(p, msg);
                plugin.notifyAdmins("上場の申請があります。/companyadmin list で確認し、/companyadmin listing approve|reject <タグ>");
            });
            case "offering", "公募" -> {
                String usage = "/company market offering <株数> <1株の値段>";
                long qty = Args.longValue(Args.need(a, 1, usage));
                BigDecimal price = Money.parse(Args.need(a, 2, usage));
                plugin.async(p, () -> m.requestOffering(u, null, qty, price, now), id -> plugin.msg(p, "§e公募を申請しました（#" + id + "）。"));
            }
            case "help" -> {
                plugin.msg(p, "取引所（上場した会社の株）。注文はその日限り。-c で会社として");
                for (String l : List.of(
                        "/company market §7上場している会社の一覧   /company market <タグ> §7板・株価・推移",
                        "/company market buy|sell <タグ> <株数> <値段|market> [-c] §7注文（買いは代金を先に預ける）",
                        "/company market orders [-c] §7自分の注文   cancel <番号> §7取り消し",
                        "/company market apply §7上場の申請（Lv" + plugin.settings().listingMinLevel + "・社員 " + plugin.settings().listingMinMembers + " 人以上）",
                        "/company market offering <株数> <値段> §7公募（上場会社が新株を売り出す）",
                        "/company tob §7公開買付   /company report [タグ] §7決算",
                        "§7値幅は前日終値の ±" + plugin.settings().priceBand.multiply(new BigDecimal(100)).stripTrailingZeros().toPlainString()
                                + "%。手数料は売り手の受取の " + plugin.settings().marketFeeRate.multiply(new BigDecimal(100)).stripTrailingZeros().toPlainString() + "%",
                        "§71/3 を超えて持つには TOB が要る。役員は自社に猶予中の重大操作があるあいだ自社株を売買できない")) {
                    p.sendMessage("§f" + l);
                }
            }
            default -> plugin.async(p, () -> m.board(u, a[0], now), l -> Args.send(p, l));
        }
    }

    private void placed(Player p, MarketService.Placed r) {
        plugin.pay(r.payouts());
        if (r.orderId() == 0) {
            plugin.msg(p, r.note());
            plugin.deliverNotices();
            return;
        }
        plugin.msg(p, "注文 #" + r.orderId() + ": " + (r.filled() > 0 ? "§a" + r.filled() + " 株約定（平均 " + Money.format(r.avgPrice()) + "）" : "まだ約定していません（板に並びました）")
                + (r.note() == null ? "" : " §7" + r.note()));
    }

    private void tob(Player p, String[] a, boolean asCo) {
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        MarketService m = plugin.market();
        String mode = a.length == 0 ? "list" : a[0].toLowerCase(Locale.ROOT);
        switch (mode) {
            case "list" -> plugin.async(p, () -> m.tobList(now), l -> Args.send(p, l));
            case "launch" -> {
                String usage = "/company tob launch <タグ> <1株の値段> <最大株数> <日数> [-c]";
                String tag = Args.need(a, 1, usage);
                BigDecimal price = Money.parse(Args.need(a, 2, usage));
                long max = Args.longValue(Args.need(a, 3, usage));
                int days = Args.integer(Args.need(a, 4, usage));
                if (asCo) {
                    plugin.async(p, () -> m.launchTob(u, true, tag, price, max, days, BigDecimal.ZERO, now), id ->
                            plugin.msg(p, "§e会社による公開買付を申請しました（#" + (-id) + "）。"));
                    return;
                }
                BigDecimal escrow = price.multiply(BigDecimal.valueOf(max)).setScale(2, RoundingMode.UP);
                plugin.charge(p, escrow, () -> m.launchTob(u, false, tag, price, max, days, escrow, now), id ->
                        plugin.msg(p, "§a公開買付 #" + id + " を始めました。代金 " + Money.format(escrow) + " を預かっています（使わなかった分は終了時に返ります）。"));
            }
            case "tender" -> {
                String usage = "/company tob tender <番号> <株数> [-c]";
                long id = Args.id(Args.need(a, 1, usage));
                long amount = Args.longValue(Args.need(a, 2, usage));
                plugin.async(p, () -> m.tender(u, asCo, id, amount, now), msg -> plugin.msg(p, msg));
            }
            case "withdraw" -> {
                long id = Args.id(Args.need(a, 1, "/company tob withdraw <番号> [-c]"));
                plugin.async(p, () -> m.withdrawTender(u, asCo, id, now), msg -> plugin.msg(p, msg));
            }
            default -> {
                plugin.msg(p, "公開買付（TOB）: 期間と値段を決めて、株主から一斉に買う");
                p.sendMessage("§f/company tob [list] §7募集中の TOB");
                p.sendMessage("§f/company tob launch <タグ> <値段> <最大株数> <日数> [-c] §7始める（代金を先に預ける）");
                p.sendMessage("§f/company tob tender <番号> <株数> [-c] §7応募   withdraw <番号> §7取り下げ");
                p.sendMessage("§7応募が上限を超えたら按分。上場会社の株を 1/3 超持つにはこれが要る");
            }
        }
    }

    // ------------------------------------------------------------------ 金融

    private void deposit(Player p, String[] a) {
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        String mode = a.length == 0 ? "mine" : a[0].toLowerCase(Locale.ROOT);
        switch (mode) {
            case "mine" -> plugin.async(p, () -> plugin.finance().myDeposits(u), l -> Args.send(p, l));
            case "banks" -> plugin.async(p, () -> plugin.finance().banks(), l -> Args.send(p, l));
            case "withdraw", "引き出し" -> {
                String usage = "/company deposit withdraw <銀行のタグ> <金額>";
                String tag = Args.need(a, 1, usage);
                BigDecimal amount = Money.parse(Args.need(a, 2, usage));
                plugin.async(p, () -> plugin.finance().withdraw(u, tag, amount, now), payout -> {
                    plugin.pay(List.of(payout));
                    plugin.msg(p, "預金を " + Money.format(amount) + " 引き出しました。");
                });
            }
            default -> {
                String tag = a[0];
                BigDecimal amount = Money.parse(Args.need(a, 1, "/company deposit <銀行のタグ> <金額>（一覧: /company deposit banks）"));
                plugin.charge(p, amount, () -> plugin.finance().deposit(u, tag, amount, now), principal ->
                        plugin.msg(p, "預金しました（残高 " + Money.format(principal) + "）。引き出し: /company deposit withdraw " + tag + " <金額>"));
            }
        }
    }

    private void loan(Player p, String[] a, boolean asCo) {
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        String mode = a.length == 0 ? "list" : a[0].toLowerCase(Locale.ROOT);
        switch (mode) {
            case "list" -> plugin.async(p, () -> plugin.finance().loans(u, asCo), l -> Args.send(p, l));
            case "offer" -> {
                String usage = "/company loan offer <相手|company:タグ> <元本> <利率%> <間隔日> <回数|利息のみ> [保証人:名前] [担保:額]";
                String who = Args.need(a, 1, usage);
                boolean request = who.startsWith("依頼:") || who.toLowerCase(Locale.ROOT).startsWith("request:");
                String guarantor = null; BigDecimal collateral = BigDecimal.ZERO;
                int optionsFrom = request ? 3 : 6;
                for (int i = optionsFrom; i < a.length; i++) {
                    String option = a[i]; int colon = option.indexOf(':');
                    if (colon < 1) throw new CompanyException("保証人:名前 または 担保:額 を指定してください。");
                    switch (option.substring(0, colon).toLowerCase(Locale.ROOT)) {
                        case "保証人", "guarantor" -> guarantor = option.substring(colon + 1);
                        case "担保", "collateral" -> {
                            String value = option.substring(colon + 1);
                            collateral = value.matches("0+(\\.0+)?") ? BigDecimal.ZERO : loanAmount(value);
                        }
                        default -> throw new CompanyException("保証人:名前 または 担保:額 を指定してください。");
                    }
                }
                final String g = guarantor; final BigDecimal col = collateral;
                if (request) {
                    long requestId = loanId(who.substring(who.indexOf(':') + 1));
                    BigDecimal rate = rate(Args.need(a, 2, "/company loan offer 依頼:<番号> <利率%> [保証人:名前] [担保:額]"));
                    plugin.async(p, () -> plugin.finance().offerRequest(u, null, requestId, rate, g, col, now), id -> offered(p, id));
                } else {
                    BigDecimal principal = loanAmount(Args.need(a, 2, usage));
                    BigDecimal rate = rate(Args.need(a, 3, usage));
                    int days = loanInteger(Args.need(a, 4, usage));
                    String count = Args.need(a, 5, usage);
                    boolean only = List.of("利息のみ", "利息だけ", "interest", "interest_only").contains(count.toLowerCase(Locale.ROOT));
                    Integer periods = only ? null : loanInteger(count);
                    plugin.async(p, () -> plugin.finance().offerLoan(u, null, who, principal, rate, days, periods,
                            only ? RepayMode.INTEREST_ONLY : RepayMode.AMORTIZED, g, col, now), id -> offered(p, id));
                }
            }
            case "accept" -> confirmLoan(plugin, p, loanId(Args.need(a, 1, "/company loan accept <番号> [-c]")));
            case "request" -> {
                String usage = "/company loan request <銀行タグ> <元本> <元利均等|利息のみ> <間隔日> [回数] [-c]";
                String tag = Args.need(a, 1, usage);
                BigDecimal principal = loanAmount(Args.need(a, 2, usage));
                RepayMode repayMode = RepayMode.parse(Args.need(a, 3, usage));
                int days = loanInteger(Args.need(a, 4, usage));
                Integer periods = repayMode == RepayMode.AMORTIZED ? loanInteger(Args.need(a, 5, usage)) : null;
                if (repayMode == RepayMode.INTEREST_ONLY && a.length > 5) throw new CompanyException("利息のみには回数を指定しません。");
                plugin.async(p, () -> plugin.finance().requestLoan(u, asCo, tag, principal, repayMode, days, periods, now), id -> {
                    plugin.msg(p, "借入依頼 #" + id + " を送りました。"); plugin.deliverNotices();
                });
            }
            case "requests" -> plugin.async(p, () -> plugin.finance().requests(u, Args.opt(a, 1), now), lines -> Args.send(p, lines));
            case "reject", "cancel" -> {
                long id = loanId(Args.need(a, 1, "/company loan " + mode + " <依頼番号>"));
                plugin.async(p, () -> plugin.finance().resolveRequest(u, id, mode.equals("reject"), now), message -> {
                    plugin.msg(p, message); plugin.deliverNotices();
                });
            }
            case "repay" -> {
                long id = loanId(Args.need(a, 1, "/company loan repay <番号> [金額] [-c]"));
                if (asCo) {
                    BigDecimal amount = a.length > 2 ? loanAmount(a[2]) : null;
                    plugin.async(p, () -> plugin.finance().repay(u, true, id, amount == null ? plugin.finance().remaining(id) : amount, now),
                            r -> plugin.msg(p, "繰り上げ返済しました。"));
                    return;
                }
                plugin.async(p, () -> a.length > 2 ? loanAmount(a[2]) : plugin.finance().remaining(id), amount ->
                        plugin.charge(p, amount, () -> plugin.finance().repay(u, false, id, amount, now), over -> {
                            if (over != null) {
                                plugin.pay(List.of(over));
                            }
                            plugin.msg(p, "繰り上げ返済しました。");
                        }));
            }
            default -> {
                plugin.msg(p, "貸付（法人の金融業）");
                p.sendMessage("§f/company loan [list] [-c] §7貸付契約と自分の依頼");
                p.sendMessage("§f/company loan offer <相手|company:タグ> <元本> <利率%> <間隔日> <回数|利息のみ> [保証人:名前] [担保:額]");
                p.sendMessage("§f/company loan offer 依頼:<番号> <利率%> [保証人:名前] [担保:額]");
                p.sendMessage("§f/company confirm <番号> §7契約へ同意（accept <番号> も同じ）");
                p.sendMessage("§f/company loan repay <番号> [金額] [-c] §7繰り上げ返済。利息のみは全額一括");
                p.sendMessage("§f/company loan request <銀行タグ> <元本> <元利均等|利息のみ> <間隔日> [回数] [-c]");
                p.sendMessage("§f/company loan requests [タグ] §7銀行への依頼   reject|cancel <依頼番号> §7断る・取り下げ");
                p.sendMessage("§f/company credit [名前|company:タグ] §7信用記録");
            }
        }
    }
    private static BigDecimal rate(String value) {
        try { return new BigDecimal(value); }
        catch (NumberFormatException e) { throw numericError("0.5"); }
    }
    private static int loanInteger(String value) {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException e) { throw numericError("7"); }
    }
    private static long loanId(String value) {
        try { return Long.parseLong(value.replace("#", "")); }
        catch (NumberFormatException e) { throw numericError("1"); }
    }
    private static BigDecimal loanAmount(String value) {
        try { return Money.parse(value); }
        catch (CompanyException e) {
            // 金額の範囲エラーは保ち、読み取り失敗だけ数値入力の案内にそろえる。
            if (e.getMessage().startsWith("金額が読めません:")) throw numericError("10000、1万");
            throw e;
        }
    }
    private static CompanyException numericError(String example) {
        return new CompanyException("数字で指定してください（例: " + example + "）");
    }
    private void offered(Player p, long id) {
        plugin.msg(p, "貸付契約 #" + id + " を申し出て、契約書を mailbox に送りました。");
        plugin.deliverNotices();
    }
    public static void confirmLoan(DomCompanyPlugin plugin, Player p, long id) {
        plugin.async(p, () -> plugin.finance().collateralDue(p.getUniqueId(), id, System.currentTimeMillis()), collateral ->
                plugin.charge(p, collateral, () -> plugin.finance().confirmLoan(p.getUniqueId(), id, collateral, System.currentTimeMillis()), result -> {
                    plugin.pay(result.payouts());
                    if (result.fundingShort()) plugin.error(p, result.message());
                    else plugin.msg(p, result.message());
                    plugin.msg(p, net.domcraft.domcompany.service.FinanceService.CONSENT);
                    plugin.deliverNotices();
                }));
    }

}
