package net.domcraft.domcompany.integration;

import java.util.List;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import net.domcraft.domcompany.service.CompanyException;
import net.domcraft.mailbox.api.MailboxApi;

/** optional な API の型は、mailbox がある場合だけ遅延ロードする。送信は非同期専用。 */
public class MailboxBridge {
    public boolean available() {
        return Bukkit.getPluginManager().isPluginEnabled("mailbox") && Access.provider() != null;
    }
    public void send(UUID to, String name, String bank, long id, ItemStack book, int days) {
        if (Bukkit.isPrimaryThread()) throw new IllegalStateException("契約書の送信は非同期で行ってください");
        if (!available()) throw new CompanyException("mailbox がないため貸付を申し込めません。");
        Access.send(to, name, bank, id, book, days);
    }

    private static final class Access {
        static MailboxApi provider() { return Bukkit.getServicesManager().load(MailboxApi.class); }
        static void send(UUID to, String name, String bank, long id, ItemStack book, int days) {
            try {
                provider().sendSystem(to, name, bank, "貸付契約書 #" + id, List.of(book), days);
            } catch (net.domcraft.mailbox.storage.StorageException e) {
                throw new CompanyException("契約書を送れませんでした。時間をおいて再度お試しください。");
            }
        }
    }
}
