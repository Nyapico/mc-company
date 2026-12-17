package net.domcraft.domcompany.loan;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import net.domcraft.domcompany.Settings;
import net.domcraft.domcompany.command.Views;
import net.domcraft.domcompany.service.Money;
import net.domcraft.domcompany.storage.CompanyStorage;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.persistence.PersistentDataType;

public final class ContractBook {
    private static final int LINE_WIDTH = 114;
    private static final int PAGE_LINES = 14;
    public record LoanView(long id, String lender, String borrower, String guarantor, BigDecimal principal,
                           BigDecimal ratePct, int intervalDays, Integer periods, RepayMode mode,
                           BigDecimal installment, BigDecimal collateral, long expiresAt) { }
    private ContractBook() { }

    public static ItemStack build(LoanView v, Settings s) {
        ItemStack book = new ItemStack(Material.WRITTEN_BOOK);
        BookMeta meta = (BookMeta) book.getItemMeta();
        meta.title(Component.text(CompanyStorage.trim("貸付契約書 #" + v.id(), 32)));
        meta.author(Component.text(CompanyStorage.trim(v.lender(), 16)));
        meta.getPersistentDataContainer().set(new NamespacedKey("domcompany", "contract"), PersistentDataType.LONG, v.id());
        List<String> clauses = List.of(
                "貸付契約書 #" + v.id() + "\n貸し手: " + v.lender() + "\n借り手: " + v.borrower() + "\n保証人: " + (v.guarantor() == null ? "なし" : v.guarantor()),
                "元本: " + Money.format(v.principal()) + "\n返し方: " + v.mode().label() + "\n利率: 1回 " + v.ratePct().stripTrailingZeros().toPlainString() + "%\n間隔: " + v.intervalDays() + "日\n"
                        + (v.mode() == RepayMode.AMORTIZED ? "回数: " + v.periods() + "回\n1回の返済額: " + Money.format(v.installment())
                        : "期限なし・元本は一括返済\n初回の利息: " + Money.format(v.installment()) + "\n各回の利息は残元本×利率（小数2桁切上げ）"),
                "担保: " + Money.format(v.collateral()) + "\n借り手の同意時に預かります。失効・完済時に返却します。\n延滞: 自動引落しの失敗は信用記録に残ります。"
                        + (v.mode() == RepayMode.INTEREST_ONLY ? "未払い利息は元本に足します。" : "未払い分の返済義務は残ります。"),
                "貸し倒れ: " + s.loanDefaultAfter + "回続けて返済を落とすと貸し倒れです。\n担保→借り手→保証人の順で残債まで回収します。",
                "個人の回収範囲と順序: 所持金→他の銀行の預金→受け取り待ちの支払い→社長を務める会社の自由資金。\n会社の借り手は、その会社の自由資金から回収します。",
                "保証人は、借り手から回収しきれない残債について同じ範囲で支払う責任を負います。残債は消えず、定期処理・ログイン時にも回収します。",
                "残債がある本人・保証人は会社の設立と加入ができません。借入の依頼・申し出の相手・保証人にもなれません。\n同じ回線の別アカウントに借り手の残債がある場合も、新しい借入はできません。",
                "申し込みの期限: " + Views.time(v.expiresAt(), s.zone) + "\n期限内に借り手と保証人の同意が必要です。資金不足で成立しないときも担保は失効まで預かります。",
                "本契約書を読んだかどうかにかかわらず、/company confirm " + v.id() + " の実行をもって本契約の全条項に同意したものとみなします");
        List<Component> pages = new ArrayList<>();
        for (String clause : clauses) {
            for (String page : paginate(clause)) pages.add(Component.text(page));
        }
        meta.pages(pages);
        book.setItemMeta(meta);
        return book;
    }

    /** 論理行は改行せず、クライアントの折り返しに必要な行数だけ見積もる。 */
    private static List<String> paginate(String text) {
        List<String> pages = new ArrayList<>();
        List<String> page = new ArrayList<>();
        int usedLines = 0;
        for (String line : text.split("\n", -1)) {
            // 1つの論理行が1ページより長い場合だけ、コードポイント境界で分割する。
            List<String> parts = new ArrayList<>();
            int start = 0, width = 0;
            for (int i = 0; i < line.length();) {
                int cp = line.codePointAt(i);
                int nextWidth = charWidth(cp);
                if (width + nextWidth > LINE_WIDTH * PAGE_LINES) {
                    parts.add(line.substring(start, i));
                    start = i;
                    width = 0;
                }
                width += nextWidth;
                i += Character.charCount(cp);
            }
            parts.add(line.substring(start));
            for (String part : parts) {
                int partWidth = part.codePoints().map(ContractBook::charWidth).sum();
                int lines = Math.max(1, (partWidth + LINE_WIDTH - 1) / LINE_WIDTH);
                if (usedLines + lines > PAGE_LINES) {
                    pages.add(String.join("\n", page));
                    page.clear();
                    usedLines = 0;
                }
                page.add(part);
                usedLines += lines;
            }
        }
        if (!page.isEmpty()) pages.add(String.join("\n", page));
        return pages;
    }

    private static int charWidth(int cp) {
        if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) return 4;
        // 半角カナ・半角ハングルはスクリプトによる全角判定から除く。
        if (cp >= 0xff61 && cp <= 0xffdc) return 6;
        Character.UnicodeScript script = Character.UnicodeScript.of(cp);
        if (script == Character.UnicodeScript.HAN || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA || script == Character.UnicodeScript.HANGUL
                || cp >= 0x2e80 && cp <= 0x303f || cp >= 0x3200 && cp <= 0x33ff
                || cp >= 0xfe10 && cp <= 0xfe1f || cp >= 0xfe30 && cp <= 0xfe6f
                || cp >= 0xff01 && cp <= 0xff60 || cp >= 0xffe0 && cp <= 0xffe6) return 9;
        return 6;
    }
}
