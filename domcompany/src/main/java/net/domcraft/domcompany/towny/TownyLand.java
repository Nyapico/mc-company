package net.domcraft.domcompany.towny;

import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.TownyUniverse;
import com.palmergames.bukkit.towny.event.DeleteTownEvent;
import com.palmergames.bukkit.towny.event.PlotPreChangeTypeEvent;
import com.palmergames.bukkit.towny.event.PlotPreClearEvent;
import com.palmergames.bukkit.towny.event.PreDeleteTownEvent;
import com.palmergames.bukkit.towny.event.TownBlockPermissionChangeEvent;
import com.palmergames.bukkit.towny.event.actions.TownyActionEvent;
import com.palmergames.bukkit.towny.event.actions.TownyBuildEvent;
import com.palmergames.bukkit.towny.event.actions.TownyDestroyEvent;
import com.palmergames.bukkit.towny.event.actions.TownyItemuseEvent;
import com.palmergames.bukkit.towny.event.actions.TownySwitchEvent;
import com.palmergames.bukkit.towny.event.plot.changeowner.PlotPreClaimEvent;
import com.palmergames.bukkit.towny.event.plot.changeowner.PlotPreUnclaimEvent;
import com.palmergames.bukkit.towny.event.plot.toggle.PlotToggleEvent;
import com.palmergames.bukkit.towny.event.town.TownPreUnclaimCmdEvent;
import com.palmergames.bukkit.towny.event.town.TownPreUnclaimEvent;
import com.palmergames.bukkit.towny.event.town.TownPreRuinedEvent;
import com.palmergames.bukkit.towny.event.town.TownRuinedEvent;
import com.palmergames.bukkit.towny.object.Resident;
import com.palmergames.bukkit.towny.object.Town;
import com.palmergames.bukkit.towny.object.TownBlock;
import com.palmergames.bukkit.towny.object.WorldCoord;
import java.util.List;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.service.LandService;
import net.domcraft.domcompany.service.LandWorld;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.DoubleChestInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;

/**
 * 会社の土地の Towny 側。Towny が無い台ではこのクラスを読み込まない（NoClassDefFoundError を避ける）。
 *
 * <p>借りている区画では、Towny の判定のあとで DomCompany が上書きする。
 * <ul>
 *   <li>建てる・壊す・開ける・使う: 借りた会社の社員だけ。町長・補佐も拒否（Towny の owntown 権限を打ち消す）。
 *       domcompany.admin を持つ運営は Towny の判定のまま</li>
 *   <li>町長の区画操作（手放し・売却・種類・権限・切り替え・中身の消去）と町の削除: 契約中は取り消す</li>
 *   <li>ホッパー・ピストンで区画の境目をまたいで物やブロックを動かすこと: 取り消す（隣の区画からの抜き取り）</li>
 *   <li>町が廃墟・削除になったら、契約を引き上げ期間に移す（その間も座標で守る）</li>
 * </ul>
 * 判定はメモリ上の写し（{@link LandService.Snapshot}）だけを見る。DB は引かない。
 */
public final class TownyLand implements LandWorld, Listener {

    private final DomCompanyPlugin plugin;
    private volatile LandService.Snapshot snap = LandService.Snapshot.EMPTY;

    public TownyLand(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    // ------------------------------------------------------------------ LandWorld

    @Override
    public Plot plotAt(Location loc) {
        TownBlock tb = TownyAPI.getInstance().getTownBlock(loc);
        if (tb == null) {
            return null;
        }
        Town town = tb.getTownOrNull();
        if (town == null) {
            return null;
        }
        return new Plot(tb.getWorldCoord().getWorldName(), tb.getX(), tb.getZ(), town.getUUID().toString(), town.getName(), !tb.hasResident());
    }

    @Override
    public String mayorTown(UUID player) {
        Resident r = TownyAPI.getInstance().getResident(player);
        if (r == null || !r.isMayor()) {
            return null;
        }
        Town t = r.getTownOrNull();
        return t == null ? null : t.getUUID().toString();
    }

    @Override
    public String townAt(String world, int x, int z) {
        TownBlock tb = TownyUniverse.getInstance().getTownBlockOrNull(new WorldCoord(world, x, z));
        Town t = tb == null ? null : tb.getTownOrNull();
        return t == null ? null : t.getUUID().toString();
    }

    @Override
    public boolean depositToTown(String townUuid, double amount, String reason) {
        Town t = TownyAPI.getInstance().getTown(UUID.fromString(townUuid));
        return t != null && t.getAccount().deposit(amount, reason);
    }

    @Override
    public void setSnapshot(LandService.Snapshot snapshot) {
        snap = snapshot;
    }

    // ------------------------------------------------------------------ 建てる・壊す・開ける・使う

    private LandService.View viewAt(Location loc) {
        if (loc == null || loc.getWorld() == null || snap.byKey().isEmpty()) {
            return null;
        }
        WorldCoord wc = WorldCoord.parseWorldCoord(loc);
        return snap.at(wc.getWorldName(), wc.getX(), wc.getZ());
    }

    /** 守る区画か（募集中は守らない。Towny の判定のまま）。 */
    private static boolean guarded(LandService.View v) {
        return v != null && !"OFFERED".equals(v.status());
    }

    private void decide(TownyActionEvent e) {
        LandService.View v = viewAt(e.getLocation());
        if (!guarded(v)) {
            return;
        }
        Player p = e.getPlayer();
        if (p.hasPermission("domcompany.admin")) {
            return;
        }
        if (snap.member(v.companyId(), p.getUniqueId())) {
            e.setCancelled(false);
        } else {
            e.setCancelled(true);
            e.setCancelMessage("この区画は [" + v.tag() + "] が借りています。");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBuild(TownyBuildEvent e) {
        decide(e);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDestroy(TownyDestroyEvent e) {
        decide(e);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSwitch(TownySwitchEvent e) {
        decide(e);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onItemuse(TownyItemuseEvent e) {
        decide(e);
    }

    // ------------------------------------------------------------------ 町長の区画操作

    /** 町長の区画操作を止める区画か（募集中も含む。引き上げ期間は含まない）。 */
    private boolean leased(TownBlock tb) {
        if (tb == null || snap.byKey().isEmpty()) {
            return false;
        }
        LandService.View v = snap.at(tb.getWorldCoord().getWorldName(), tb.getX(), tb.getZ());
        return v != null && !"GRACE".equals(v.status());
    }

    private static final String LOCKED = "この区画は会社向けに出しているため変えられません（/company land town で確認。"
            + "募集中なら /company land withdraw、貸し出し中なら /company land notice で解約の予告）。";

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onUnclaim(TownPreUnclaimEvent e) {
        if (leased(e.getTownBlock())) {
            e.setCancelled(true);
            e.setCancelMessage(LOCKED);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onUnclaimCmd(TownPreUnclaimCmdEvent e) {
        List<WorldCoord> sel = e.getUnclaimSelection();
        if (sel == null) {
            return;
        }
        for (WorldCoord wc : sel) {
            LandService.View v = snap.at(wc.getWorldName(), wc.getX(), wc.getZ());
            if (v != null && !"GRACE".equals(v.status())) {
                e.setCancelled(true);
                e.setCancelMessage(LOCKED);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlotClaim(PlotPreClaimEvent e) {
        if (leased(e.getTownBlock())) {
            e.setCancelled(true);
            e.setCancelMessage(LOCKED);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlotUnclaim(PlotPreUnclaimEvent e) {
        if (leased(e.getTownBlock())) {
            e.setCancelled(true);
            e.setCancelMessage(LOCKED);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onType(PlotPreChangeTypeEvent e) {
        if (leased(e.getTownBlock())) {
            e.setCancelled(true);
            e.setCancelMessage(LOCKED);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPerm(TownBlockPermissionChangeEvent e) {
        if (leased(e.getTownBlock())) {
            e.setCancelled(true);
            e.setCancelMessage(LOCKED);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onToggle(PlotToggleEvent e) {
        if (leased(e.getTownBlock())) {
            e.setCancelled(true);
            e.setCancelMessage(LOCKED);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onClear(PlotPreClearEvent e) {
        if (leased(e.getTownBlock())) {
            e.setCancelled(true);
            e.setCancelMessage(LOCKED);
        }
    }

    // ------------------------------------------------------------------ 町の削除・廃墟

    /**
     * 町長が自分で町を消す・廃墟にする・合併させる（COMMAND / MERGED）のは、会社に貸している間は止める。
     * 維持費の未払い・破産・住民がいなくなった・運営のコマンドは止めない
     * （止めると維持費を払わずに町を延命する抜け道になる）。止めなかった場合は契約が引き上げ期間に移る。
     * 本番は town_ruins が有効なので、/town delete は削除ではなく廃墟化（TownPreRuinedEvent）として来る。
     */
    private String blockRemoval(Town t, DeleteTownEvent.Cause cause, CommandSender by) {
        if (t == null || !snap.liveTowns().contains(t.getUUID().toString())) {
            return null;
        }
        if (cause != DeleteTownEvent.Cause.COMMAND && cause != DeleteTownEvent.Cause.MERGED) {
            return null;
        }
        if (by != null && (by.hasPermission("towny.admin") || by.hasPermission("domcompany.admin"))) {
            return null;
        }
        return "会社に貸している区画があるので、町を消す・廃墟にする・合併することはできません。"
                + "先に /company land notice で解約を予告し、契約が終わってからにしてください。";
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPreDelete(PreDeleteTownEvent e) {
        String why = blockRemoval(e.getTown(), e.getCause(), e.getSender());
        if (why != null) {
            e.setCancelled(true);
            e.setCancelMessage(why);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPreRuin(TownPreRuinedEvent e) {
        String why = blockRemoval(e.getTown(), e.getCause(), e.getSender());
        if (why != null) {
            e.setCancelled(true);
            e.setCancelMessage(why);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeleted(DeleteTownEvent e) {
        townGone(e.getTownUUID());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRuined(TownRuinedEvent e) {
        if (e.getTown() != null) {
            townGone(e.getTown().getUUID());
        }
    }

    private void townGone(UUID town) {
        if (town == null) {
            return;
        }
        long now = System.currentTimeMillis();
        plugin.runAsync(() -> {
            plugin.land().onTownGone(town.toString(), now);
            plugin.refreshLand();
            plugin.deliverNotices();
        });
    }

    // ------------------------------------------------------------------ 境目をまたぐ移動

    private String keyAt(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return null;
        }
        WorldCoord wc = WorldCoord.parseWorldCoord(loc);
        return LandService.key(wc.getWorldName(), wc.getX(), wc.getZ());
    }

    private boolean guardedKey(String k) {
        return k != null && guarded(snap.byKey().get(k));
    }

    /** a と b が別の区画で、どちらかが借りられている。 */
    private boolean crosses(Location a, Location b) {
        String ka = keyAt(a);
        String kb = keyAt(b);
        if (ka == null || kb == null || ka.equals(kb)) {
            return false;
        }
        return guardedKey(ka) || guardedKey(kb);
    }

    /** 区画の境目をまたぐラージチェスト（片側から開くと、借りた側の中身まで見える）。 */
    private boolean splitDouble(Inventory inv) {
        return inv instanceof DoubleChestInventory d && crosses(d.getLeftSide().getLocation(), d.getRightSide().getLocation());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(InventoryMoveItemEvent e) {
        if (snap.byKey().isEmpty()) {
            return;
        }
        Inventory src = e.getSource();
        Inventory dst = e.getDestination();
        if (crosses(src.getLocation(), dst.getLocation()) || splitDouble(src) || splitDouble(dst)) {
            e.setCancelled(true);
            return;
        }
        // ホッパー付きトロッコなどの乗り物は、区画の中で吸ってから外へ走れる。借りた区画のコンテナとは物をやり取りさせない
        if ((dst.getHolder(false) instanceof Entity && guardedKey(keyAt(src.getLocation())))
                || (src.getHolder(false) instanceof Entity && guardedKey(keyAt(dst.getLocation())))) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent e) {
        if (snap.byKey().isEmpty() || e.getPlayer().hasPermission("domcompany.admin")) {
            return;
        }
        if (splitDouble(e.getInventory())) {
            e.setCancelled(true);
            e.getPlayer().sendMessage("§c会社に貸している区画の境目をまたぐラージチェストは開けません。片側を壊して分けてください。");
        }
    }

    /** 境目をまたいでラージチェストができないように、隣の区画のチェストと並べて置かせない。 */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        Material m = e.getBlockPlaced().getType();
        if (snap.byKey().isEmpty() || (m != Material.CHEST && m != Material.TRAPPED_CHEST)) {
            return;
        }
        Block b = e.getBlockPlaced();
        for (BlockFace f : new BlockFace[] {BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST}) {
            Block n = b.getRelative(f);
            if (n.getType() == m && crosses(b.getLocation(), n.getLocation())) {
                e.setCancelled(true);
                e.getPlayer().sendMessage("§c会社に貸している区画の境目では、チェストを並べて置けません。");
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        if (snap.byKey().isEmpty()) {
            return;
        }
        if (crosses(e.getBlock().getLocation(), e.getBlock().getRelative(e.getDirection()).getLocation())) {
            e.setCancelled(true);
            return;
        }
        for (Block b : e.getBlocks()) {
            if (crosses(e.getBlock().getLocation(), b.getLocation())
                    || crosses(b.getLocation(), b.getRelative(e.getDirection()).getLocation())) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        if (snap.byKey().isEmpty()) {
            return;
        }
        for (Block b : e.getBlocks()) {
            if (crosses(e.getBlock().getLocation(), b.getLocation())
                    || crosses(b.getLocation(), b.getRelative(e.getDirection()).getLocation())) {
                e.setCancelled(true);
                return;
            }
        }
    }
}
