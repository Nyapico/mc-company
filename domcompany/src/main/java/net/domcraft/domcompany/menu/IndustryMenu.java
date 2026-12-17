package net.domcraft.domcompany.menu;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.CompanyType;
import net.domcraft.domcompany.model.Industry;
import net.domcraft.domcompany.service.Money;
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

/**
 * 業種の組み立て画面。項目を左クリックで1段上げ、右クリックで1段下げた「下書き」を作り、
 * 確定ボタンで差額を会社口座から払って反映する。押せるのは社長・副社長だけ（他の人は見るだけ）。
 * 名前の変更は文字で: /company industry name <名前>
 */
public final class IndustryMenu implements Listener {

    private static final int[] OPTION_SLOTS = {10, 11, 12, 13, 14};
    private static final int CONFIRM = 16;
    private static final int RESET = 26;
    private static final int TITLE = 4;
    private static final int PRESET_FROM = 19;

    static final class Holder implements InventoryHolder {
        final String tag;
        final CompanyType type;
        final Industry current;
        final boolean officer;
        final Map<Integer, Industry> presets = new HashMap<>();
        Industry draft;
        Inventory inventory;

        Holder(Company co, boolean officer) {
            this.tag = co.tag();
            this.type = co.type();
            this.current = co.industry();
            this.officer = officer;
            this.draft = co.industry();
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final DomCompanyPlugin plugin;

    public IndustryMenu(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    public void open(Player p, String tag) {
        UUID u = p.getUniqueId();
        plugin.async(p, () -> plugin.companies().view(u, tag), x -> {
            Holder h = new Holder(x.co(), x.officer());
            Inventory inv = Bukkit.createInventory(h, 27, "業種 " + x.co().display());
            h.inventory = inv;
            render(h);
            p.openInventory(inv);
        });
    }

    private void render(Holder h) {
        Settings s = plugin.settings();
        Inventory inv = h.inventory;
        inv.clear();
        Industry d = h.draft;
        inv.setItem(TITLE, item(Material.NAME_TAG, "§6" + d.label(),
                "§7いま: §f" + h.current.label() + " §7（" + h.current.summary() + "）",
                "§7下書き: §f" + d.summary(),
                "",
                "§8名前の変更: /company industry name <名前>"));
        Material[] icons = {Material.EMERALD, Material.CHEST, Material.HOPPER, Material.GRASS_BLOCK, Material.GOLD_INGOT};
        Industry.Option[] opts = Industry.Option.values();
        for (int i = 0; i < opts.length; i++) {
            Industry.Option o = opts[i];
            int lv = d.level(o);
            int max = s.industryMax(o);
            List<String> lore = new ArrayList<>();
            lore.add("§71段: §f" + o.step() + (o == Industry.Option.BUYBACK ? "（" + s.buybackRowsPerStep + " 行）" : ""));
            lore.add("§7段: §f" + lv + " / " + max + (h.current.level(o) != lv ? " §8（いま " + h.current.level(o) + "）" : ""));
            if (lv < max) {
                Industry up = d.with(o, lv + 1);
                lore.add("§7次の段: §f+" + Money.format(s.industryCost(up).subtract(s.industryCost(d)))
                        + " §7・週 +" + Money.format(s.industryWeekly(up).subtract(s.industryWeekly(d))));
            } else {
                lore.add("§8最大です");
            }
            if (o == Industry.Option.BANK && h.type != CompanyType.CORPORATION) {
                lore.add("§c法人だけが持てます");
            }
            if (h.officer) {
                lore.add("");
                lore.add("§e左クリック: 1段上げる  右クリック: 1段下げる");
            }
            ItemStack it = item(icons[i], "§6" + o.label(), lore.toArray(new String[0]));
            it.setAmount(Math.max(1, Math.min(64, lv)));
            inv.setItem(OPTION_SLOTS[i], it);
        }
        int slot = PRESET_FROM;
        h.presets.clear();
        for (Industry p : s.industryPresets.values()) {
            if (slot > 25) {
                break;
            }
            inv.setItem(slot, item(Material.PAPER, "§fひな形: " + p.label(), "§7" + p.summary(),
                    "§7初期費用 " + Money.format(s.industryCost(p)) + " ・週 " + Money.format(s.industryWeekly(p)),
                    "", h.officer ? "§eクリックで下書きをこの構成にする（名前も変わる）" : "§8社長・副社長が選べます"));
            h.presets.put(slot, p);
            slot++;
        }
        BigDecimal cost = plugin.companies().industryChangeCost(h.current, d);
        BigDecimal weekNow = s.industryWeekly(h.current);
        BigDecimal weekNew = s.industryWeekly(d);
        boolean changed = !h.current.equals(d);
        inv.setItem(CONFIRM, item(changed ? Material.LIME_CONCRETE : Material.GRAY_CONCRETE,
                changed ? "§a確定する" : "§7変更なし",
                "§7払う額（差額・会社口座から）: §f" + Money.format(cost),
                "§7業種の維持費: §f週 " + Money.format(weekNow) + " → " + Money.format(weekNew),
                "§8下げても返金はありません。変えたら " + (s.industryCooldownMillis / Settings.DAY) + " 日は変えられません",
                "", h.officer ? (changed ? "§eクリックで確定" : "") : "§8社長・副社長だけが確定できます"));
        if (changed) {
            inv.setItem(RESET, item(Material.BARRIER, "§c下書きを戻す", "§7いまの構成に戻します"));
        }
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Holder h)) {
            return;
        }
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p) || e.getClickedInventory() != e.getView().getTopInventory() || !h.officer) {
            return;
        }
        int slot = e.getRawSlot();
        Settings s = plugin.settings();
        for (int i = 0; i < OPTION_SLOTS.length; i++) {
            if (OPTION_SLOTS[i] == slot) {
                Industry.Option o = Industry.Option.values()[i];
                int lv = h.draft.level(o);
                int next = e.isRightClick() ? lv - 1 : lv + 1;
                if (next < 0 || next > s.industryMax(o)) {
                    return;
                }
                if (o == Industry.Option.BANK && next > 0 && h.type != CompanyType.CORPORATION) {
                    plugin.error(p, "銀行は法人だけが持てます。");
                    return;
                }
                h.draft = h.draft.with(o, next);
                render(h);
                return;
            }
        }
        Industry preset = h.presets.get(slot);
        if (preset != null) {
            if (preset.bank() && h.type != CompanyType.CORPORATION) {
                plugin.error(p, "銀行は法人だけが持てます。");
                return;
            }
            h.draft = preset;
            render(h);
            return;
        }
        if (slot == RESET) {
            h.draft = h.current;
            render(h);
            return;
        }
        if (slot == CONFIRM && !h.current.equals(h.draft)) {
            Industry next = h.draft;
            BigDecimal cost = plugin.companies().industryChangeCost(h.current, next);
            UUID u = p.getUniqueId();
            p.closeInventory();
            plugin.async(p, () -> plugin.companies().changeIndustry(u, h.tag, next, cost, System.currentTimeMillis()), msg -> {
                plugin.msg(p, msg);
                plugin.deliverNotices();
            });
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Holder) {
            e.setCancelled(true);
        }
    }

    @SuppressWarnings("deprecation")
    private static ItemStack item(Material mat, String name, String... lore) {
        ItemStack it = new ItemStack(mat);
        ItemMeta meta = it.getItemMeta();
        meta.setDisplayName(name);
        meta.setLore(List.of(lore));
        it.setItemMeta(meta);
        return it;
    }
}
