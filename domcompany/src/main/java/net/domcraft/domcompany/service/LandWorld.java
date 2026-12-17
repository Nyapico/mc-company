package net.domcraft.domcompany.service;

import java.util.UUID;
import org.bukkit.Location;

/**
 * 会社の土地の、Towny 側の窓口。Towny がある台（Main）でだけ実体がある（{@code towny.TownyLand}）。
 * Towny の型をこのファイルの外へ出さないための境目。メインスレッドから呼ぶこと。
 */
public interface LandWorld {

    /** Towny の区画。townOwned は住民の私有でない（町が持っている）こと。 */
    record Plot(String world, int x, int z, String townUuid, String townName, boolean townOwned) {
    }

    /** その場所の区画。荒野なら null。 */
    Plot plotAt(Location loc);

    /** その人が町長なら町の UUID、でなければ null。 */
    String mayorTown(UUID player);

    /** 区画をいま持っている町の UUID。荒野なら null。 */
    String townAt(String world, int x, int z);

    /** 町の口座へ入れる。 */
    boolean depositToTown(String townUuid, double amount, String reason);

    /** 区画を守るための写しを差し替える。 */
    void setSnapshot(LandService.Snapshot snapshot);
}
