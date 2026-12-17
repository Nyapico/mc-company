package net.domcraft.domcompany.loan;

import java.util.Locale;
import net.domcraft.domcompany.service.CompanyException;

public enum RepayMode {
    AMORTIZED("元利均等"), INTEREST_ONLY("利息のみ");
    private final String label;
    RepayMode(String label) { this.label = label; }
    public String label() { return label; }
    public static RepayMode parse(String text) {
        return switch (text.toLowerCase(Locale.ROOT)) {
            case "元利均等", "均等", "amortized" -> AMORTIZED;
            case "利息のみ", "利息だけ", "interest", "interest_only" -> INTEREST_ONLY;
            default -> throw new CompanyException("返し方は 元利均等 または 利息のみ です。");
        };
    }
}
