package net.domcraft.domcompany.menu;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.service.VaultService;
import net.domcraft.domcompany.storage.ItemCodec;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

/**
 * 会社倉庫の画面。本物のアイテムを出し入れするので、dupe を作らないことを最優先にする。
 *
 * <ul>
 *   <li>開く前に DB のロックを取る（同じページを2人で開かせない。3台をまたいでも効く）</li>
 *   <li>権限が無い向きの操作はクリックの段階で止める（あとから戻すのでは遅い）</li>
 *   <li>保存は1本のスレッドで順番に行う（自動保存と閉じたときの保存が追い越さないように）</li>
 *   <li>保存に失敗したら、画面を閉じて手元を倉庫（DB）に合わせて戻す。戻し切れない分はファイルと運営への通知に残す</li>
 * </ul>
 */
public final class VaultMenu implements Listener {

    static final class Holder implements InventoryHolder {
        final UUID viewer;
        final long companyId;
        final int page;
        final boolean canPut;
        final boolean canTake;
        final String token;
        final boolean claim;
        volatile long rev;
        /** 最後に保存を頼んだ中身（出し入れの記録の差分の元）。メインスレッドだけが触る。 */
        ItemStack[] saved;
        /** DB に書けたと確かめた中身。保存用のスレッドが書き、失敗したときの戻しの基準にする。 */
        volatile ItemStack[] persisted;
        /** 一度でも保存に失敗したら立てる。以後の保存はしない（DB は persisted のまま）。 */
        volatile boolean failed;
        Inventory inventory;
        boolean closed;
        boolean saveScheduled;

        Holder(UUID viewer, VaultService.Opened o) {
            this.viewer = viewer;
            this.companyId = o.companyId();
            this.page = o.page();
            this.canPut = o.canPut();
            this.canTake = o.canTake();
            this.token = o.token();
            this.claim = o.claim();
            this.rev = o.rev();
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final DomCompanyPlugin plugin;
    private final ExecutorService saver = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DomCompany-vault-saver");
        t.setDaemon(true);
        return t;
    });

    public VaultMenu(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    public void open(Player p, String tag, int page) {
        UUID u = p.getUniqueId();
        String server = plugin.settings().serverName;
        show(p, () -> plugin.vault().open(u, tag, page, server, System.currentTimeMillis()));
    }

    /** 解散した会社の倉庫を引き取る（出すだけ）。 */
    public void openClaim(Player p, long companyId, int page) {
        UUID u = p.getUniqueId();
        String server = plugin.settings().serverName;
        show(p, () -> plugin.vault().openClaim(u, companyId, page, server, System.currentTimeMillis()));
    }

    private void show(Player p, DomCompanyPlugin.DbTask<VaultService.Opened> load) {
        UUID u = p.getUniqueId();
        plugin.async(p, load, o -> {
            if (!p.isOnline()) {
                plugin.runAsync(() -> plugin.vault().release(o.companyId(), o.page(), o.token()));
                return;
            }
            ItemStack[] items;
            try {
                items = ItemCodec.decode(o.data(), 54);
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.SEVERE, "倉庫を読めませんでした（会社 " + o.companyId() + " p" + o.page() + "）", e);
                plugin.error(p, "倉庫の中身を読めませんでした。運営に連絡してください（中身は消えていません）。");
                plugin.runAsync(() -> plugin.vault().release(o.companyId(), o.page(), o.token()));
                return;
            }
            Holder h = new Holder(u, o);
            String title = o.display() + " 倉庫 " + o.page() + "/" + o.pages() + (o.pageName() == null ? "" : " " + o.pageName());
            Inventory inv = Bukkit.createInventory(h, 54, title.length() > 60 ? title.substring(0, 60) : title);
            h.inventory = inv;
            inv.setContents(items);
            h.saved = snapshot(inv);
            h.persisted = h.saved;
            p.openInventory(inv);
            if (!o.canTake() || !o.canPut()) {
                String what = !o.canPut() && !o.canTake() ? "見るだけです（入れる・出すはできません）"
                        : !o.canTake() ? "入れるだけです（出すことはできません）"
                        : "出すだけです（入れることはできません）";
                plugin.msg(p, "§7このページでは" + what + "。");
            }
        });
    }

    // ------------------------------------------------------------------ クリックの制限

    @EventHandler(priority = EventPriority.LOWEST)
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Holder h)) {
            return;
        }
        if (h.closed) {
            e.setCancelled(true);
            return;
        }
        boolean top = e.getClickedInventory() == e.getView().getTopInventory();
        boolean bottom = e.getClickedInventory() == e.getView().getBottomInventory();
        InventoryAction a = e.getAction();
        boolean ok;
        if (top) {
            ok = switch (a) {
                case PICKUP_ALL, PICKUP_HALF, PICKUP_ONE, PICKUP_SOME, DROP_ALL_SLOT, DROP_ONE_SLOT,
                     MOVE_TO_OTHER_INVENTORY, COLLECT_TO_CURSOR -> h.canTake;
                case PLACE_ALL, PLACE_ONE, PLACE_SOME -> h.canPut;
                case SWAP_WITH_CURSOR, HOTBAR_SWAP, HOTBAR_MOVE_AND_READD -> h.canTake && h.canPut;
                case NOTHING -> true;
                default -> false;
            };
        } else if (bottom) {
            ok = switch (a) {
                case MOVE_TO_OTHER_INVENTORY -> h.canPut;
                case COLLECT_TO_CURSOR -> h.canTake;
                default -> true;
            };
        } else {
            ok = a == InventoryAction.NOTHING || a == InventoryAction.DROP_ALL_CURSOR || a == InventoryAction.DROP_ONE_CURSOR;
        }
        if (!ok) {
            e.setCancelled(true);
        }
    }

    /**
     * 出し入れがあったら 0.5 秒後に保存する（20 秒ごとの途中保存だけだと、その間に台が落ちたとき
     * 手元は MPB に保存され、倉庫は古いまま、という複製の余地が残るため）。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void afterClick(InventoryClickEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Holder h) {
            scheduleSave(h);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void afterDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Holder h) {
            scheduleSave(h);
        }
    }

    private void scheduleSave(Holder h) {
        if (h.closed || h.saveScheduled) {
            return;
        }
        h.saveScheduled = true;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            h.saveScheduled = false;
            if (!h.closed && changed(h)) {
                queueSave(h, false);
            }
        }, 10L);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrag(InventoryDragEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Holder h)) {
            return;
        }
        for (int raw : e.getRawSlots()) {
            if (raw < 54 && (!h.canPut || h.closed)) {
                e.setCancelled(true);
                return;
            }
        }
    }

    // ------------------------------------------------------------------ 保存

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent e) {
        if (e.getInventory().getHolder() instanceof Holder h && !h.closed) {
            h.closed = true;
            queueSave(h, true);
        }
    }

    /**
     * 20秒ごと: ロックの延長と、変わっていれば途中保存。延長できない（ロックを失った・除名された・
     * 出す権限が無くなった）ときは画面を閉じる。閉じるときの保存は token で照合するので、
     * ロックを失っていれば失敗して戻しに回る。
     */
    public void tick() {
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof Holder h && !h.closed) {
                plugin.runAsync(() -> {
                    boolean keep;
                    try {
                        keep = plugin.vault().heartbeat(h.companyId, h.page, h.viewer, h.token, h.claim, h.canPut, h.canTake, now);
                    } catch (net.domcraft.domcompany.service.CompanyException ex) {
                        keep = false;
                    }
                    if (!keep) {
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            if (!h.closed && p.isOnline() && p.getOpenInventory().getTopInventory().getHolder() == h) {
                                plugin.msg(p, "§7倉庫の画面を閉じました（権限が変わったか、開いていられる時間が切れました）。");
                                p.closeInventory();
                            }
                        });
                    }
                });
                if (changed(h)) {
                    queueSave(h, false);
                }
            }
        }
    }

    /** 止めるとき: 開いている倉庫をすべてこのスレッドで保存して閉じる。 */
    public void shutdown() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof Holder h && !h.closed) {
                h.closed = true;
                queueSave(h, true);
                p.closeInventory();
            }
        }
        saver.shutdown();
        try {
            if (!saver.awaitTermination(20, TimeUnit.SECONDS)) {
                plugin.getLogger().severe("倉庫の保存が 20 秒で終わりませんでした。");
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean changed(Holder h) {
        ItemStack[] now = h.inventory.getContents();
        for (int i = 0; i < 54; i++) {
            ItemStack a = h.saved[i];
            ItemStack b = now[i];
            boolean ea = ItemCodec.empty(a);
            boolean eb = ItemCodec.empty(b);
            if (ea != eb || (!ea && (!a.isSimilar(b) || a.getAmount() != b.getAmount()))) {
                return true;
            }
        }
        return false;
    }

    /** メインスレッドで中身を固めてから、保存用のスレッドに渡す。 */
    private void queueSave(Holder h, boolean release) {
        if (h.failed) {
            return;
        }
        ItemStack[] current = snapshot(h.inventory);
        List<ItemCodec.Count> diff = ItemCodec.diff(h.saved, current);
        byte[] data = ItemCodec.encode(current);
        h.saved = current;
        if (diff.isEmpty() && !release) {
            return;
        }
        long now = System.currentTimeMillis();
        VaultService vault = plugin.vault();
        saver.submit(() -> {
            if (h.failed) {
                return;
            }
            try {
                if (diff.isEmpty()) {
                    vault.release(h.companyId, h.page, h.token);
                    return;
                }
                h.rev = saveWithRetry(vault, h, data, diff, release, now);
                h.persisted = current;
            } catch (Exception ex) {
                // 書けていたのに返事だけが失われた（コミットのあとの通信断）なら、成功として扱う。
                // ここで戻しに回すと、保存済みの品を返して複製・取った品を取り上げて消失になる
                try {
                    VaultService.Page now2 = vault.current(h.companyId, h.page);
                    if (now2 != null && java.util.Arrays.equals(now2.data(), data)) {
                        h.rev = now2.rev();
                        h.persisted = current;
                        if (release) {
                            vault.release(h.companyId, h.page, h.token);
                        }
                        plugin.getLogger().warning("倉庫の保存の返事が失われましたが、中身は書けていました（会社 " + h.companyId + " p" + h.page + "）");
                        return;
                    }
                } catch (Exception again) {
                    plugin.getLogger().log(Level.WARNING, "倉庫の中身を照合できませんでした", again);
                }
                h.failed = true;
                plugin.getLogger().log(Level.SEVERE, "倉庫の保存に失敗しました（会社 " + h.companyId + " p" + h.page
                        + "）。画面を閉じて手元を倉庫に合わせて戻します", ex);
                dump(h, data);
                if (saver.isShutdown()) {
                    // 止める途中はメインスレッドに戻せない。ファイルとログだけが手がかりになる
                    report(h, "台の停止中に保存できませんでした。手元の戻しはしていません");
                    return;
                }
                Bukkit.getScheduler().runTask(plugin, () -> recover(h));
            }
        });
    }

    /** DB の一時的なエラーは 3 回まで待って書き直す。ロック切れ・他の書き込み（StaleException）は待っても直らない。 */
    private long saveWithRetry(VaultService vault, Holder h, byte[] data, List<ItemCodec.Count> diff, boolean release, long now)
            throws Exception {
        long wait = 500;
        for (int i = 0; ; i++) {
            try {
                return vault.save(h.companyId, h.page, h.viewer, h.token, data, h.rev, diff, release, now);
            } catch (java.sql.SQLException ex) {
                if (i >= 2) {
                    throw ex;
                }
                Thread.sleep(wait);
                wait *= 2;
            }
        }
    }

    /**
     * 保存に失敗した画面を閉じ、手元を DB（persisted）に合わせる。
     * DB にあるのに手元へ取った品は取り上げ、手元から入れたのに DB に無い品は返す。
     * 取り上げられなかった分（もう手元に無い）は、運営への通知に残す。
     */
    private void recover(Holder h) {
        h.closed = true;
        Player p = Bukkit.getPlayer(h.viewer);
        ItemStack[] gui = snapshot(h.inventory);
        List<ItemCodec.Count> diff = ItemCodec.diff(h.persisted, gui);
        if (p == null || !p.isOnline()) {
            report(h, "保存に失敗し、本人がオフラインのため手元を戻せませんでした。差分: " + String.join(", ", describe(diff)));
            return;
        }
        if (p.getOpenInventory().getTopInventory().getHolder() == h) {
            p.closeInventory();
        }
        List<String> missing = new ArrayList<>();
        for (ItemCodec.Count d : diff) {
            if (d.amount() < 0) {
                int left = takeFrom(p, d.template(), -d.amount());
                if (left > 0) {
                    missing.add(left + " " + ItemCodec.describe(d.template()));
                }
            } else {
                giveBack(p, d.template(), d.amount());
            }
        }
        plugin.runAsync(() -> plugin.vault().release(h.companyId, h.page, h.token));
        plugin.error(p, "倉庫の保存に失敗したため、画面を閉じて出し入れを取り消しました。もう一度開き直してください。");
        report(h, "保存に失敗したため手元を戻しました。" + (missing.isEmpty() ? "すべて戻せました。"
                : "取り上げきれなかった分: " + String.join(", ", missing)));
    }

    /** 手元（カーソル・持ち物・オフハンド）から同じ品を n 個取り上げる。返り値は取り上げきれなかった数。 */
    private static int takeFrom(Player p, ItemStack template, int n) {
        ItemStack cursor = p.getItemOnCursor();
        if (!ItemCodec.empty(cursor) && cursor.isSimilar(template)) {
            int k = Math.min(n, cursor.getAmount());
            cursor.setAmount(cursor.getAmount() - k);
            p.setItemOnCursor(cursor.getAmount() <= 0 ? null : cursor);
            n -= k;
        }
        ItemStack[] inv = p.getInventory().getContents();
        for (int i = 0; i < inv.length && n > 0; i++) {
            ItemStack it = inv[i];
            if (!ItemCodec.empty(it) && it.isSimilar(template)) {
                int k = Math.min(n, it.getAmount());
                it.setAmount(it.getAmount() - k);
                p.getInventory().setItem(i, it.getAmount() <= 0 ? null : it);
                n -= k;
            }
        }
        return n;
    }

    private static void giveBack(Player p, ItemStack template, int n) {
        while (n > 0) {
            ItemStack it = template.clone();
            int k = Math.min(n, it.getMaxStackSize());
            it.setAmount(k);
            for (ItemStack rest : p.getInventory().addItem(it).values()) {
                p.getWorld().dropItemNaturally(p.getLocation(), rest);
            }
            n -= k;
        }
    }

    /** 運営への通知（Discord の対象）とログに残す。DB への記録はメインスレッドでは行わない。 */
    private void report(Holder h, String what) {
        String msg = "倉庫 会社" + h.companyId + " p" + h.page + " " + h.viewer + ": " + what;
        plugin.getLogger().severe(msg);
        long now = System.currentTimeMillis();
        DomCompanyPlugin.DbRunnable rec = () -> plugin.vault().reportFailure(h.companyId, h.viewer, msg, now);
        if (Bukkit.isPrimaryThread()) {
            plugin.runAsync(rec);
            return;
        }
        try {
            rec.run();
        } catch (Exception ex) {
            plugin.getLogger().log(Level.SEVERE, "倉庫の失敗を記録できませんでした", ex);
        }
    }

    private void dump(Holder h, byte[] data) {
        try {
            File dir = new File(plugin.getDataFolder(), "vault-conflicts");
            dir.mkdirs();
            File f = new File(dir, h.companyId + "-p" + h.page + "-" + System.currentTimeMillis() + "-" + h.viewer + ".b64");
            Files.writeString(f.toPath(), data == null ? "" : Base64.getEncoder().encodeToString(data));
        } catch (Exception ex) {
            plugin.getLogger().log(Level.SEVERE, "倉庫の中身を書き出せませんでした", ex);
        }
    }

    private static ItemStack[] snapshot(Inventory inv) {
        ItemStack[] src = inv.getContents();
        ItemStack[] out = new ItemStack[54];
        for (int i = 0; i < 54 && i < src.length; i++) {
            out[i] = ItemCodec.empty(src[i]) ? null : src[i].clone();
        }
        return out;
    }

    public static List<String> describe(List<ItemCodec.Count> diff) {
        List<String> out = new ArrayList<>();
        for (ItemCodec.Count d : diff) {
            out.add((d.amount() > 0 ? "+" : "") + d.amount() + " " + ItemCodec.describe(d.template()));
        }
        return out;
    }
}
