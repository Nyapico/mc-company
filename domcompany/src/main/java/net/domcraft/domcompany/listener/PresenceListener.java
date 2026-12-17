package net.domcraft.domcompany.listener;

import java.util.List;
import java.util.UUID;
import net.domcraft.domcompany.DomCompanyPlugin;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** 最終ログインの記録（失踪判定に使う）・通知の表示・プレースホルダの読み直し。 */
public final class PresenceListener implements Listener {

    private final DomCompanyPlugin plugin;

    public PresenceListener(DomCompanyPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        UUID uuid = p.getUniqueId();
        String name = p.getName();
        String ip = p.getAddress() == null ? null : p.getAddress().getAddress().getHostAddress();
        plugin.runAsync(() -> {
            long now = System.currentTimeMillis();
            plugin.storage().db.tx(c -> {
                plugin.storage().upsertPlayer(c, uuid, name, now);
                return null;
            });
            plugin.ops().joined(uuid, ip, now);
            plugin.collectDebts(uuid, now);
            plugin.cache().refresh(List.of(uuid));
            plugin.deliverNotices();
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        UUID uuid = e.getPlayer().getUniqueId();
        plugin.cache().forget(uuid);
        plugin.runAsync(() -> {
            plugin.storage().db.tx(c -> {
                plugin.storage().touch(c, List.of(uuid), System.currentTimeMillis());
                return null;
            });
            plugin.ops().quit(uuid);
        });
    }
}
