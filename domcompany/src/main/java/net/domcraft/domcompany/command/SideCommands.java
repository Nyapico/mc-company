package net.domcraft.domcompany.command;

import java.util.Arrays;
import java.util.List;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.service.CompanyException;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

/** /cc（会社チャット）と /shop（会社ショップ）。 */
public final class SideCommands implements CommandExecutor, TabCompleter {

    private final DomCompanyPlugin plugin;
    private final EconomyCommands economy;

    public SideCommands(DomCompanyPlugin plugin) {
        this.plugin = plugin;
        this.economy = new EconomyCommands(plugin);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("ゲーム内から使ってください。");
            return true;
        }
        try {
            if (command.getName().equalsIgnoreCase("cc")) {
                if (args.length == 0) {
                    throw new CompanyException("使い方: /cc <発言>（別の会社へは /cc @タグ <発言>）");
                }
                String tag = null;
                String[] rest = args;
                if (args[0].startsWith("@") && args.length > 1) {
                    tag = args[0].substring(1);
                    rest = Arrays.copyOfRange(args, 1, args.length);
                }
                economy.chat(p, tag, String.join(" ", rest));
            } else if (args.length >= 2 && args[1].equalsIgnoreCase("list")) {
                listShop(p, args[0]);
            } else if (args.length >= 3 && args[1].equalsIgnoreCase("buy")) {
                buy(p, args[0], Args.id(args[2]), args.length > 3 ? Args.integer(args[3]) : 1);
            } else {
                int page = args.length >= 2 && args[1].matches("\\d+") ? Args.integer(args[1]) : 1;
                plugin.shopMenu().open(p, Args.need(args, 0, "/shop <会社のタグ> [ページ]（文字で: /shop <タグ> list ・ /shop <タグ> buy <番号> [個数]）"), page);
            }
        } catch (CompanyException e) {
            plugin.error(p, e.getMessage());
        }
        return true;
    }

    /** 画面を使わずに見る（統合版や、クリックしにくいとき用）。 */
    private void listShop(Player p, String tag) {
        plugin.async(p, () -> plugin.shop().shop(tag), s -> {
            plugin.msg(p, s.company().display() + " のショップ");
            for (net.domcraft.domcompany.service.ShopService.Listing l : s.listings()) {
                p.sendMessage("§e#" + l.id() + " §f" + l.label() + " §a1個 " + net.domcraft.domcompany.service.Money.format(l.price())
                        + " §7在庫 " + l.stock() + " §8→ /shop " + s.company().tag() + " buy " + l.id() + " [個数]");
            }
            if (s.listings().isEmpty()) {
                p.sendMessage("§7商品がありません。");
            }
        });
    }

    /** 画面を使わずに買う。 */
    private void buy(Player p, String tag, long id, int amount) {
        if (amount <= 0 || amount > 64 * 9) {
            throw new CompanyException("個数は 1〜576 にしてください。");
        }
        java.util.UUID u = p.getUniqueId();
        plugin.async(p, () -> {
            for (net.domcraft.domcompany.service.ShopService.Listing l : plugin.shop().shop(tag).listings()) {
                if (l.id() == id) {
                    return l;
                }
            }
            throw new CompanyException(tag + " のショップに #" + id + " はありません。");
        }, l -> {
            java.math.BigDecimal total = l.price().multiply(java.math.BigDecimal.valueOf(amount));
            org.bukkit.inventory.ItemStack template = net.domcraft.domcompany.storage.ItemCodec.decodeOne(l.item());
            plugin.charge(p, total, () -> plugin.shop().buy(u, id, amount, l.price(), System.currentTimeMillis()), b -> {
                java.util.List<org.bukkit.inventory.ItemStack> give = new java.util.ArrayList<>();
                int left = b.amount();
                while (left > 0) {
                    org.bukkit.inventory.ItemStack it = template.clone();
                    int k = Math.min(left, template.getMaxStackSize());
                    it.setAmount(k);
                    give.add(it);
                    left -= k;
                }
                plugin.give(p, give);
                plugin.msg(p, b.display() + " で " + l.label() + " を " + b.amount() + " 個、" + net.domcraft.domcompany.service.Money.format(b.total()) + " で買いました。");
            });
        });
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return List.of();
    }
}
