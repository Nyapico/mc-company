package net.domcraft.domcompany.economy;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Vault 経由の入出金。
 *
 * <p><b>返り値を必ず見る。</b> domeconomy に「引き落としの失敗を見ずに振り込む」作りがあり、
 * そこはお金が増えうる穴だった。同じ踏み方をしないよう、ここに閉じ込めて全部確認する。
 */
public final class VaultEconomy {

    private final JavaPlugin plugin;

    public VaultEconomy(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public boolean isReady() {
        return economy() != null;
    }

    public double balance(OfflinePlayer player) {
        Economy economy = economy();
        return economy == null ? 0 : economy.getBalance(player);
    }

    public boolean has(OfflinePlayer player, double amount) {
        return balance(player) >= amount;
    }

    /** 引き落とす。成功したときだけ true。 */
    public boolean withdraw(OfflinePlayer player, double amount) {
        Economy economy = economy();
        if (economy == null || amount <= 0) {
            return false;
        }
        EconomyResponse response = economy.withdrawPlayer(player, amount);
        if (!response.transactionSuccess()) {
            plugin.getLogger().warning("引き落とせませんでした（" + player.getName() + " / " + amount
                    + "）: " + response.errorMessage);
            return false;
        }
        return true;
    }

    /** 振り込む。成功したときだけ true。 */
    public boolean deposit(OfflinePlayer player, double amount) {
        Economy economy = economy();
        if (economy == null || amount <= 0) {
            return false;
        }
        EconomyResponse response = economy.depositPlayer(player, amount);
        if (!response.transactionSuccess()) {
            plugin.getLogger().severe("振り込めませんでした（" + player.getName() + " / " + amount
                    + "）: " + response.errorMessage);
            return false;
        }
        return true;
    }

    private Economy economy() {
        RegisteredServiceProvider<Economy> provider =
                Bukkit.getServicesManager().getRegistration(Economy.class);
        return provider == null ? null : provider.getProvider();
    }
}
