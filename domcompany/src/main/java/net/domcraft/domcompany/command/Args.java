package net.domcraft.domcompany.command;

import java.util.Arrays;
import java.util.List;
import net.domcraft.domcompany.DomCompanyPlugin;
import net.domcraft.domcompany.service.CompanyException;
import org.bukkit.command.CommandSender;

/** サブコマンドの引数の読み方。 */
final class Args {

    private Args() {
    }

    static String need(String[] a, int i, String usage) {
        if (a.length <= i || a[i].isBlank()) {
            throw new CompanyException("使い方: " + usage);
        }
        return a[i];
    }

    static String opt(String[] a, int i) {
        return a.length > i && !a[i].isBlank() ? a[i] : null;
    }

    static String rest(String[] a, int from) {
        return a.length > from ? String.join(" ", Arrays.copyOfRange(a, from, a.length)) : null;
    }

    static int page(String[] a, int i) {
        try {
            return a.length > i ? Math.max(1, Integer.parseInt(a[i])) : 1;
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    static int integer(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new CompanyException("数字が読めません: " + s);
        }
    }

    static long longValue(String s) {
        try {
            return Long.parseLong(s.replace(",", ""));
        } catch (NumberFormatException e) {
            throw new CompanyException("数字が読めません: " + s);
        }
    }

    static long id(String s) {
        try {
            return Long.parseLong(s.replace("#", ""));
        } catch (NumberFormatException e) {
            throw new CompanyException("番号が読めません: " + s);
        }
    }

    /** -c（会社として）が付いているか。付いていれば取り除いた配列を返す。 */
    static boolean asCompany(String[] a) {
        for (String s : a) {
            if (s.equalsIgnoreCase("-c") || s.equalsIgnoreCase("--company")) {
                return true;
            }
        }
        return false;
    }

    static String[] strip(String[] a) {
        return Arrays.stream(a).filter(s -> !s.equalsIgnoreCase("-c") && !s.equalsIgnoreCase("--company")).toArray(String[]::new);
    }

    static void send(CommandSender to, List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            to.sendMessage(i == 0 ? DomCompanyPlugin.PREFIX + lines.get(i) : lines.get(i));
        }
    }
}
