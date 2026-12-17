package net.domcraft.domcompany.menu;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.service.Money;
import net.domcraft.domcompany.service.ShopService;
import net.domcraft.domcompany.storage.ItemCodec;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/** 会社ショップの売り場。左クリックで1個、シフト+左クリックで1スタック買う。画面の品は見本で、渡すのは新しく作った品。 */
public final class ShopMenu implements Listener {

    /** 1ページに並べる商品の数（下の1段は案内とページ送り）。 */
    static final int PER_PAGE = 45;
    static final int PREV = 45;
    static final int INFO = 49;
    static final int NEXT = 53;

    static final class Holder implements InventoryHolder {
        final String tag;
        final int page;
        final int pages;
        final Map<Integer, ShopService.Listing> bySlot = new HashMap<>();
        final Map<Integer, ItemStack> templates = new HashMap<>();
        Inventory inventory;

        Holder(String tag, int page, int pages) {
            this.tag = tag;
            this.page = page;
            this.pages = pages;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final DomCompanyPlugin plugin;

    public ShopMenu(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    public void open(Player p, String tag) {
        open(p, tag, 1);
    }

    @SuppressWarnings("deprecation")
    public void open(Player p, String tag, int page) {
        plugin.async(p, () -> plugin.shop().shop(tag), s -> {
            List<ShopService.Listing> all = s.listings();
            int pages = Math.max(1, (all.size() + PER_PAGE - 1) / PER_PAGE);
            int pg = Math.max(1, Math.min(page, pages));
            Holder h = new Holder(s.company().tag(), pg, pages);
            String title = "ショップ " + s.company().display() + (pages > 1 ? " " + pg + "/" + pages : "");
            Inventory inv = Bukkit.createInventory(h, 54, title.length() > 60 ? title.substring(0, 60) : title);
            h.inventory = inv;
            int slot = 0;
            for (ShopService.Listing l : all.subList((pg - 1) * PER_PAGE, Math.min(all.size(), pg * PER_PAGE))) {
                ItemStack template = ItemCodec.decodeOne(l.item());
                ItemStack show = template.clone();
                ItemMeta meta = show.getItemMeta();
                List<String> lore = meta.hasLore() && meta.getLore() != null ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
                lore.add("");
                lore.add("§a1個 " + Money.format(l.price()));
                lore.add(l.stock() > 0 ? "§7在庫 " + l.stock() + " 個" : "§c売り切れ");
                lore.add("§8左クリック: 1個 / シフト+左: 1スタック  #" + l.id());
                lore.add("§8統合版・まとめ買い: /shop " + s.company().tag() + " buy " + l.id() + " <個数>");
                meta.setLore(lore);
                show.setItemMeta(meta);
                inv.setItem(slot, show);
                h.bySlot.put(slot, l);
                h.templates.put(slot, template);
                slot++;
            }
            ItemStack info = new ItemStack(Material.EMERALD);
            ItemMeta meta = info.getItemMeta();
            meta.setDisplayName("§6" + s.company().display());
            meta.setLore(List.of("§7売上は会社の口座に入ります。", "§7品出し（社員）: 手に持って /company shop add <値段>",
                    "§7" + pg + " / " + pages + " ページ（" + all.size() + " 品）"));
            info.setItemMeta(meta);
            inv.setItem(INFO, info);
            if (pg > 1) {
                inv.setItem(PREV, button("§e← 前のページ", "§7" + (pg - 1) + " ページ目へ"));
            }
            if (pg < pages) {
                inv.setItem(NEXT, button("§e次のページ →", "§7" + (pg + 1) + " ページ目へ"));
            }
            p.openInventory(inv);
        });
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Holder h)) {
            return;
        }
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p) || e.getClickedInventory() != e.getView().getTopInventory()) {
            return;
        }
        if (e.getRawSlot() == PREV && h.page > 1) {
            open(p, h.tag, h.page - 1);
            return;
        }
        if (e.getRawSlot() == NEXT && h.page < h.pages) {
            open(p, h.tag, h.page + 1);
            return;
        }
        ShopService.Listing l = h.bySlot.get(e.getRawSlot());
        if (l == null || !e.isLeftClick()) {
            return;
        }
        ItemStack template = h.templates.get(e.getRawSlot());
        int n = e.isShiftClick() ? Math.min(l.stock(), template.getMaxStackSize()) : 1;
        if (n <= 0) {
            plugin.error(p, "売り切れです。");
            return;
        }
        BigDecimal total = l.price().multiply(BigDecimal.valueOf(n));
        UUID u = p.getUniqueId();
        p.closeInventory();
        plugin.charge(p, total, () -> plugin.shop().buy(u, l.id(), n, l.price(), System.currentTimeMillis()), b -> {
            List<ItemStack> give = new ArrayList<>();
            int left = b.amount();
            while (left > 0) {
                ItemStack it = template.clone();
                int k = Math.min(left, template.getMaxStackSize());
                it.setAmount(k);
                give.add(it);
                left -= k;
            }
            plugin.give(p, give);
            plugin.msg(p, b.display() + " で " + b.listing().label() + " を " + b.amount() + " 個、" + Money.format(b.total()) + " で買いました。");
        });
    }

    @SuppressWarnings("deprecation")
    private static ItemStack button(String name, String lore) {
        ItemStack it = new ItemStack(Material.ARROW);
        ItemMeta meta = it.getItemMeta();
        meta.setDisplayName(name);
        meta.setLore(List.of(lore));
        it.setItemMeta(meta);
        return it;
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Holder) {
            e.setCancelled(true);
        }
    }
}
