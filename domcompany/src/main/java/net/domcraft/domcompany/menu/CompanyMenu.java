package net.domcraft.domcompany.menu;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.command.Views;
import net.domcraft.domcompany.model.Company;
import net.domcraft.domcompany.model.Member;
import net.domcraft.domcompany.model.PendingAction;
import net.domcraft.domcompany.model.Perm;
import net.domcraft.domcompany.model.Rank;
import net.domcraft.domcompany.service.Money;
import net.domcraft.domcompany.storage.CompanyStorage.RankSetting;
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
import org.bukkit.inventory.meta.SkullMeta;

/**
 * 閲覧用の画面。操作ボタンは置かず、説明文に対応するコマンドを書く。
 * 物の出し入れはすべて止める（この画面に本物のアイテムは入れない）。
 */
public final class CompanyMenu implements Listener {

    private static final int[] COMPANY_SLOTS = {11, 13, 15};

    private static final class Holder implements InventoryHolder {
        private final Map<Integer, Long> companyBySlot = new HashMap<>();
        private final Map<Integer, String> actions = new HashMap<>();
        private String tag;
        private final boolean detail;
        private Inventory inventory;

        Holder(boolean detail) {
            this.detail = detail;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final DomCompanyPlugin plugin;

    public CompanyMenu(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    // ------------------------------------------------------------------ 一覧

    public void open(Player p) {
        UUID u = p.getUniqueId();
        plugin.async(p, () -> plugin.storage().db.read(c -> {
            List<Views.Info> out = new ArrayList<>();
            for (Company co : plugin.storage().companiesOf(c, u)) {
                out.add(Views.load(c, plugin.storage(), co));
            }
            int invites = plugin.storage().invitedCompanies(c, u, System.currentTimeMillis()).size();
            return new Object[] {out, invites};
        }), data -> {
            @SuppressWarnings("unchecked")
            List<Views.Info> infos = (List<Views.Info>) data[0];
            int invites = (Integer) data[1];
            if (infos.size() == 1 && invites == 0) {
                openDetail(p, infos.get(0));
                return;
            }
            Holder h = new Holder(false);
            Inventory inv = Bukkit.createInventory(h, 27, "会社");
            h.inventory = inv;
            for (int i = 0; i < infos.size() && i < COMPANY_SLOTS.length; i++) {
                Views.Info d = infos.get(i);
                Company co = d.co();
                Member me = find(d, u);
                inv.setItem(COMPANY_SLOTS[i], item(Material.WRITABLE_BOOK, "§6" + co.display(),
                        "§7" + co.type().label() + "・" + co.industry().label() + "・Lv" + co.level(),
                        "§7あなたの階級: §f" + (me == null ? "?" : d.ranks().get(me.rank()).displayName()),
                        "§7社員: §f" + d.members().size() + "人",
                        "",
                        "§eクリックで詳しく"));
                h.companyBySlot.put(COMPANY_SLOTS[i], co.id());
            }
            if (infos.isEmpty()) {
                inv.setItem(13, item(Material.BARRIER, "§fどの会社にも所属していません",
                        "§7設立: /company create <個人|法人> <業種> <タグ> <社名>",
                        "§7個人事業 " + Money.format(plugin.settings().soleCost) + " / 法人 " + Money.format(plugin.settings().corpCost),
                        "§7会社の一覧: /company list"));
            }
            inv.setItem(22, item(Material.PAPER, "§f届いている招待: " + invites + " 件",
                    "§7/company invites で一覧", "§7/company accept <タグ> で入社"));
            p.openInventory(inv);
        });
    }

    // ------------------------------------------------------------------ 詳細

    private void openDetail(Player p, long companyId) {
        plugin.async(p, () -> plugin.storage().db.read(c -> {
            Company co = plugin.storage().company(c, companyId, false);
            return co == null ? null : Views.load(c, plugin.storage(), co);
        }), d -> {
            if (d == null) {
                plugin.error(p, "その会社はもうありません。");
                return;
            }
            openDetail(p, d);
        });
    }

    private void openDetail(Player p, Views.Info d) {
        Settings s = plugin.settings();
        Company co = d.co();
        long now = System.currentTimeMillis();
        Member me = find(d, p.getUniqueId());
        boolean officer = me != null && (me.rank().isOfficer() || me.uuid().equals(co.actingUuid()));
        Holder h = new Holder(true);
        Inventory inv = Bukkit.createInventory(h, 54, co.display());
        h.inventory = inv;
        Settings.Level lv = s.level(co.level());
        Settings.Level next = s.nextLevel(co.level());

        inv.setItem(4, item(Material.NAME_TAG, "§6" + co.display(),
                "§7形: §f" + co.type().label() + "  §7業種: §f" + co.industry().label(),
                "§7業種の中身: §f" + co.industry().summary(),
                "§7状態: §f" + co.status().label() + (co.suspended(now) ? " §c業務停止中" : ""),
                "§7設立: §f" + Views.time(co.createdAt(), s.zone),
                "",
                "§eクリックで業種の画面を開く",
                "§8形の変更: /company type <個人|法人>",
                "§8業種: /company industry"));
        h.actions.put(4, "industry");
        inv.setItem(19, item(Material.GOLD_INGOT, "§6会社口座",
                "§7残高: §a" + Money.format(co.balance()),
                "§7自由に使える額: §f" + Money.format(co.free(s.reserveRatio)),
                "§7資本金: §f" + Money.format(co.capital()),
                "",
                "§8入金: /company bank deposit <金額>",
                "§8出金: /company bank withdraw <金額>",
                "§8台帳: /company bank log"));
        List<String> levelLore = new ArrayList<>();
        levelLore.add("§7人数上限: §f" + lv.memberCap() + "人");
        levelLore.add("§7維持費: §f週 " + Money.format(s.weeklyFee(co.level(), co.industry())) + " §7次回 " + Views.time(co.nextFeeAt(), s.zone));
        if (s.industryWeekly(co.industry()).signum() > 0) {
            levelLore.add("§8（うち業種の分 " + Money.format(s.industryWeekly(co.industry())) + "）");
        }
        if (co.unpaidCount() > 0) {
            levelLore.add("§c維持費の未払い: " + co.unpaidCount() + " 回（" + s.dormantAfter + " 回で休眠・" + s.liquidateAfter + " 回で清算）");
        }
        if (next != null) {
            levelLore.add("");
            levelLore.add("§7次の Lv" + next.level() + ": 昇格費 " + Money.format(next.cost()) + "・社員 " + next.minMembers()
                    + "人・設立から " + next.minDays() + "日");
            levelLore.add("§8/company levelup");
        }
        inv.setItem(21, item(Material.EXPERIENCE_BOTTLE, "§6会社レベル " + co.level(), levelLore.toArray(new String[0])));

        List<String> rankLore = new ArrayList<>();
        for (Rank r : Rank.values()) {
            RankSetting rs = d.ranks().get(r);
            if (r.isOfficer()) {
                rankLore.add("§f" + rs.displayName() + " §7全権");
                continue;
            }
            StringBuilder perms = new StringBuilder();
            for (Perm pm : Perm.values()) {
                if (pm.in(rs.perms())) {
                    perms.append(perms.length() == 0 ? "" : "・").append(pm.label());
                }
            }
            rankLore.add("§f" + rs.displayName() + " §7" + (perms.length() == 0 ? "権限なし" : perms));
        }
        inv.setItem(23, item(Material.IRON_HELMET, "§6階級と権限", rankLore.toArray(new String[0])));

        List<String> pendLore = new ArrayList<>();
        for (PendingAction pa : d.pending()) {
            pendLore.add("§e#" + pa.id() + " §f" + pa.kind().label() + " §7→ " + Views.time(pa.executeAt(), s.zone));
        }
        if (pendLore.isEmpty()) {
            pendLore.add("§7ありません");
        }
        pendLore.add("");
        pendLore.add("§8取り消し: /company cancel <番号>" + (officer ? "" : "（社長・副社長）"));
        pendLore.add("§8申請: /company vice add|remove・transfer・disband");
        inv.setItem(25, item(Material.CLOCK, "§6猶予中の重大操作", pendLore.toArray(new String[0])));

        int slot = 36;
        for (Member m : d.members()) {
            if (slot >= 54) {
                break;
            }
            ItemStack head = new ItemStack(Material.PLAYER_HEAD);
            ItemMeta meta = head.getItemMeta();
            if (meta instanceof SkullMeta sm) {
                sm.setOwningPlayer(Bukkit.getOfflinePlayer(m.uuid()));
            }
            meta.setDisplayName("§f" + m.name());
            List<String> lore = new ArrayList<>();
            lore.add("§7" + d.ranks().get(m.rank()).displayName() + (m.uuid().equals(co.actingUuid()) ? " §e(社長代行)" : ""));
            lore.add("§7入社: " + Views.time(m.joinedAt(), s.zone));
            lore.add("§7最終ログイン: " + Views.time(m.lastSeen(), s.zone));
            meta.setLore(lore);
            head.setItemMeta(meta);
            inv.setItem(slot++, head);
        }
        h.tag = co.tag();
        inv.setItem(28, item(Material.CHEST, "§6会社倉庫", "§7" + plugin.settings().vaultPages(co.level(), co.industry()) + " ページ（1ページ54枠）",
                "", "§eクリックで 1 ページ目を開く", "§8/company vault <ページ>"));
        h.actions.put(28, "vault");
        inv.setItem(30, item(Material.HOPPER, "§6納品箱（買い取り）", "§7買取表の品を入れると会社が買い取る", "", "§eクリックで開く",
                "§8買取表: /company buyback"));
        h.actions.put(30, "deliver");
        inv.setItem(32, item(Material.EMERALD, "§6会社ショップ", "§7商品 " + s.shopRows(co.level(), co.industry()) + " 種類まで",
                "", "§eクリックで開く", "§8品出し: /company shop add <値段>"));
        h.actions.put(32, "shop");
        inv.setItem(33, item(Material.GRASS_BLOCK, "§6会社の土地", "§7借りられる区画: " + s.maxLeases(co.level(), co.industry()),
                "", "§eクリックで借りている区画の一覧", "§8借りる: /company land list → rent <番号>"));
        h.actions.put(33, "land");
        if (s.stockEnabled && co.isCorporation()) {
            inv.setItem(34, item(Material.PAPER, "§6株", "§7発行済 " + co.sharesIssued() + " 株" + (co.listed() ? "（上場）" : "（非上場）"),
                    "", "§eクリックで株の情報", "§8/company stock help"));
            h.actions.put(34, "stock");
        }
        inv.setItem(31, item(Material.PLAYER_HEAD, "§6社員 " + d.members().size() + "/" + lv.memberCap() + "人",
                d.members().size() > 18 ? "§7下に出るのは 18 人まで。全員は /company info" : "§7下に全員",
                "§8招待: /company invite <名前>", "§8除名: /company kick <名前>", "§8階級: /company rank <名前> <階級>"));
        p.openInventory(inv);
    }

    // ------------------------------------------------------------------ イベント

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Holder h)) {
            return;
        }
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p) || e.getClickedInventory() != e.getView().getTopInventory()) {
            return;
        }
        if (h.detail) {
            String action = h.actions.get(e.getRawSlot());
            if (action == null) {
                return;
            }
            p.closeInventory();
            switch (action) {
                case "vault" -> plugin.vaultMenu().open(p, h.tag, 1);
                case "deliver" -> plugin.deliverMenu().open(p, h.tag);
                case "shop" -> plugin.shopMenu().open(p, h.tag);
                case "industry" -> plugin.industryMenu().open(p, h.tag);
                case "land" -> {
                    p.closeInventory();
                    plugin.async(p, () -> plugin.land().mine(p.getUniqueId(), h.tag), l -> {
                        for (int i = 0; i < l.size(); i++) {
                            p.sendMessage(i == 0 ? DomCompanyPlugin.PREFIX + l.get(i) : l.get(i));
                        }
                    });
                }
                case "stock" -> {
                    if (!plugin.settings().stockEnabled) {
                        plugin.msg(p, "株の機能は現在使えません。");
                        return;
                    }
                    plugin.async(p, () -> plugin.stocks().info(p.getUniqueId(), h.tag), lines -> {
                        for (int i = 0; i < lines.size(); i++) {
                            p.sendMessage(i == 0 ? DomCompanyPlugin.PREFIX + lines.get(i) : lines.get(i));
                        }
                    });
                }
                default -> {
                }
            }
            return;
        }
        Long id = h.companyBySlot.get(e.getRawSlot());
        if (id != null) {
            openDetail(p, id);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Holder) {
            e.setCancelled(true);
        }
    }

    // ------------------------------------------------------------------ 補助

    private static Member find(Views.Info d, UUID u) {
        for (Member m : d.members()) {
            if (m.uuid().equals(u)) {
                return m;
            }
        }
        return null;
    }

    private static ItemStack item(Material mat, String name, String... lore) {
        ItemStack it = new ItemStack(mat);
        ItemMeta meta = it.getItemMeta();
        meta.setDisplayName(name);
        meta.setLore(List.of(lore));
        it.setItemMeta(meta);
        return it;
    }
}
