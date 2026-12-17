package net.domcraft.domcompany.menu;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.service.GovernanceService.Payout;
import net.domcraft.domcompany.service.Money;
import net.domcraft.domcompany.storage.ItemCodec;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

/**
 * 納品箱。品を入れて閉じると、買取表にある品だけが買い取られ、残りは手元に返る。
 * 切断で閉じたときは買い取らずにその場で返す（切断後に返すと、保存済みの所持品に入らず消える）。
 */
public final class DeliverMenu implements Listener {

    static final class Holder implements InventoryHolder {
        final String tag;
        Inventory inventory;

        Holder(String tag) {
            this.tag = tag;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final DomCompanyPlugin plugin;

    public DeliverMenu(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    public void open(Player p, String tag) {
        UUID u = p.getUniqueId();
        plugin.async(p, () -> plugin.companies().view(u, tag), x -> {
            Holder h = new Holder(x.co().tag());
            Inventory inv = Bukkit.createInventory(h, 27, "納品箱 " + x.co().display());
            h.inventory = inv;
            p.openInventory(inv);
            plugin.msg(p, "§7買取表の品を入れて閉じてください。買取表に無い品は返します。");
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent e) {
        if (!(e.getInventory().getHolder() instanceof Holder h) || !(e.getPlayer() instanceof Player p)) {
            return;
        }
        List<ItemStack> items = new ArrayList<>();
        for (ItemStack it : e.getInventory().getContents()) {
            if (!ItemCodec.empty(it)) {
                items.add(it.clone());
            }
        }
        e.getInventory().clear();
        if (items.isEmpty()) {
            return;
        }
        if (e.getReason() == InventoryCloseEvent.Reason.DISCONNECT) {
            plugin.give(p, items);
            return;
        }
        UUID u = p.getUniqueId();
        ItemStack[] arr = items.toArray(new ItemStack[0]);
        plugin.async(p, () -> {
            try {
                return plugin.buyback().deliver(u, h.tag, arr, System.currentTimeMillis());
            } catch (Exception ex) {
                Bukkit.getScheduler().runTask(plugin, () -> plugin.give(p, items));
                throw ex;
            }
        }, d -> {
            plugin.give(p, d.leftovers());
            if (d.paid().signum() > 0) {
                plugin.pay(List.of(new Payout(d.companyId(), u, d.paid(), true, "納品（" + d.display() + "）")));
                plugin.msg(p, d.display() + " に納品しました。§a" + Money.format(d.paid()) + " §fを受け取りました。");
            } else {
                plugin.msg(p, "買い取れる品はありませんでした。");
            }
            for (String l : d.lines()) {
                p.sendMessage(l);
            }
        });
    }
}
