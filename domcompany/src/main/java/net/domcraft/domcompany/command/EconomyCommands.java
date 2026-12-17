package net.domcraft.domcompany.command;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.service.CompanyException;
import net.domcraft.domcompany.service.Money;
import net.domcraft.domcompany.storage.ItemCodec;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * 第2段のサブコマンド: vault / buyback / deliver / shop / salary / payslip / bonus / chat。
 * {@link CompanyCommand} から、知らないサブコマンドを渡される。
 */
final class EconomyCommands {

    static final List<String> SUBS = List.of("vault", "buyback", "deliver", "shop", "salary", "payslip", "bonus", "chat");

    private final DomCompanyPlugin plugin;

    EconomyCommands(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    boolean handle(Player p, String sub, String[] a) {
        switch (sub) {
            case "vault", "倉庫" -> vault(p, a);
            case "buyback", "買取" -> buyback(p, a);
            case "deliver", "納品" -> plugin.deliverMenu().open(p, Args.opt(a, 0));
            case "shop" -> shop(p, a);
            case "salary", "給与" -> salary(p, a);
            case "payslip", "明細" -> plugin.async(p, () -> plugin.payroll().payslips(p.getUniqueId(), Args.page(a, 0)),
                    lines -> Args.send(p, lines));
            case "bonus", "賞与" -> {
                String usage = "/company bonus <all|階級|名前> <1人あたりの金額> [メモ]";
                String spec = Args.need(a, 0, usage);
                BigDecimal each = Money.parse(Args.need(a, 1, usage));
                String memo = Args.rest(a, 2);
                UUID u = p.getUniqueId();
                plugin.async(p, () -> plugin.payroll().bonus(u, null, spec, each, memo, System.currentTimeMillis()), o -> {
                    plugin.msg(p, o.message());
                    plugin.pay(o.payouts());
                    plugin.deliverNotices();
                });
            }
            case "chat" -> {
                String text = Args.rest(a, 0);
                if (text == null) {
                    throw new CompanyException("使い方: /cc <発言>（/company chat <発言> でも同じ）");
                }
                chat(p, null, text);
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    void chat(Player p, String tag, String text) {
        UUID u = p.getUniqueId();
        String name = p.getName();
        plugin.async(p, () -> plugin.chat().send(u, name, tag, text, System.currentTimeMillis()), t ->
                plugin.getLogger().info("[会社チャット] [" + t + "] " + name + ": " + text));
    }

    // ------------------------------------------------------------------ 倉庫

    private void vault(Player p, String[] a) {
        UUID u = p.getUniqueId();
        String first = a.length == 0 ? "1" : a[0].toLowerCase(Locale.ROOT);
        switch (first) {
            case "set" -> {
                String usage = "/company vault set <ページ> <name|view|put|take> <値>";
                int page = Args.integer(Args.need(a, 1, usage));
                String field = Args.need(a, 2, usage);
                String value = Args.need(a, 3, usage);
                plugin.async(p, () -> plugin.vault().configure(u, null, page, field, String.join(" ", Arrays.copyOfRange(a, 3, a.length))),
                        msg -> plugin.msg(p, msg));
            }
            case "log" -> plugin.async(p, () -> plugin.vault().logLines(u, null, Args.page(a, 1)), lines -> Args.send(p, lines));
            case "claim" -> {
                if (a.length < 2) {
                    plugin.async(p, () -> plugin.vault().claims(u), list -> {
                        if (list.isEmpty()) {
                            plugin.msg(p, "引き取れる倉庫はありません。");
                            return;
                        }
                        plugin.msg(p, "引き取れる倉庫（解散した会社）");
                        for (Company co : list) {
                            p.sendMessage("§f" + co.display() + " §7→ /company vault claim " + co.id() + " [ページ]");
                        }
                    });
                } else {
                    plugin.vaultMenu().openClaim(p, Args.integer(a[1]), a.length > 2 ? Args.integer(a[2]) : 1);
                }
            }
            default -> {
                int page = Args.integer(first);
                plugin.vaultMenu().open(p, Args.opt(a, 1), page);
            }
        }
    }

    // ------------------------------------------------------------------ 買い取り

    private void buyback(Player p, String[] a) {
        UUID u = p.getUniqueId();
        String mode = a.length == 0 ? "list" : a[0].toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        switch (mode) {
            case "list" -> plugin.async(p, () -> plugin.buyback().list(u, Args.opt(a, 1)), lines -> Args.send(p, lines));
            case "add" -> {
                String usage = "/company buyback add <1個の値段> [週の上限] [倉庫ページ]（品を手に持って）";
                BigDecimal price = Money.parse(Args.need(a, 1, usage));
                int quota = a.length > 2 ? Args.integer(a[2]) : 0;
                int page = a.length > 3 ? Args.integer(a[3]) : 1;
                ItemStack held = p.getInventory().getItemInMainHand().clone();
                plugin.async(p, () -> plugin.buyback().add(u, null, held, price, quota, page, now), msg -> plugin.msg(p, msg));
            }
            case "price", "quota", "remove" -> {
                String usage = "/company buyback " + mode + " <番号>" + (mode.equals("remove") ? "" : " <値>");
                long id = Args.id(Args.need(a, 1, usage));
                String value = mode.equals("remove") ? "" : Args.need(a, 2, usage);
                plugin.async(p, () -> plugin.buyback().update(u, null, id, mode, value), msg -> plugin.msg(p, msg));
            }
            default -> throw new CompanyException("/company buyback [list|add|price|quota|remove]");
        }
    }

    // ------------------------------------------------------------------ ショップ

    private void shop(Player p, String[] a) {
        UUID u = p.getUniqueId();
        String mode = a.length == 0 ? "help" : a[0].toLowerCase(Locale.ROOT);
        switch (mode) {
            case "open" -> plugin.shopMenu().open(p, Args.need(a, 1, "/company shop open <タグ>（/shop <タグ> でも同じ）"));
            case "add" -> {
                BigDecimal price = a.length > 1 ? Money.parse(a[1]) : null;
                ItemStack held = p.getInventory().getItemInMainHand();
                if (ItemCodec.empty(held)) {
                    throw new CompanyException("並べる品を手に持ってください。");
                }
                ItemStack taken = held.clone();
                p.getInventory().setItemInMainHand(null);
                plugin.async(p, () -> {
                    try {
                        return plugin.shop().stock(u, null, taken, price);
                    } catch (Exception e) {
                        org.bukkit.Bukkit.getScheduler().runTask(plugin, () -> plugin.give(p, List.of(taken)));
                        throw e;
                    }
                }, msg -> plugin.msg(p, msg));
            }
            case "remove" -> {
                long id = Args.id(Args.need(a, 1, "/company shop remove <番号> [個数]"));
                int amount = a.length > 2 ? Args.integer(a[2]) : 0;
                plugin.async(p, () -> plugin.shop().unstock(u, null, id, amount), r -> {
                    ItemStack template = ItemCodec.decodeOne((byte[]) r[0]);
                    int n = (Integer) r[1];
                    List<ItemStack> give = new ArrayList<>();
                    while (n > 0) {
                        ItemStack it = template.clone();
                        int k = Math.min(n, template.getMaxStackSize());
                        it.setAmount(k);
                        give.add(it);
                        n -= k;
                    }
                    plugin.give(p, give);
                    plugin.msg(p, "#" + id + " を " + r[1] + " 個下げました。");
                });
            }
            case "price" -> {
                long id = Args.id(Args.need(a, 1, "/company shop price <番号> <値段>"));
                BigDecimal price = Money.parse(Args.need(a, 2, "/company shop price <番号> <値段>"));
                plugin.async(p, () -> plugin.shop().setPrice(u, null, id, price), msg -> plugin.msg(p, msg));
            }
            default -> {
                plugin.msg(p, "会社ショップ（小売業）");
                p.sendMessage("§f/shop <タグ> §7売り場を開く");
                p.sendMessage("§f/company shop add [値段] §7手に持った品を並べる（同じ品は補充）");
                p.sendMessage("§f/company shop remove <番号> [個数] §7下げる   /company shop price <番号> <値段>");
            }
        }
    }

    // ------------------------------------------------------------------ 給与

    private void salary(Player p, String[] a) {
        UUID u = p.getUniqueId();
        long now = System.currentTimeMillis();
        String mode = a.length == 0 ? "show" : a[0].toLowerCase(Locale.ROOT);
        switch (mode) {
            case "show" -> plugin.async(p, () -> plugin.payroll().show(u, Args.opt(a, 1), now), lines -> Args.send(p, lines));
            case "set" -> {
                String usage = "/company salary set <階級|名前> <金額>（0 で消す）";
                String target = Args.need(a, 1, usage);
                String raw = Args.need(a, 2, usage);
                BigDecimal amount = raw.equals("0") ? BigDecimal.ZERO : Money.parse(raw);
                plugin.async(p, () -> plugin.payroll().setSalary(u, null, target, amount), msg -> plugin.msg(p, msg));
            }
            case "cycle", "on", "off" -> {
                String value = mode.equals("on") || mode.equals("off") ? "" : Args.need(a, 1, "/company salary " + mode + " <値>");
                plugin.async(p, () -> plugin.payroll().configure(u, null, mode, value, now), msg -> plugin.msg(p, msg));
            }
            default -> throw new CompanyException("/company salary [show|set|cycle|on|off]");
        }
    }
}
