package net.domcraft.domcompany.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;

/** 金額の読み書き。「50万」「1,000」「2.5万」も受け付ける。 */
public final class Money {

    private static final BigDecimal MAN = new BigDecimal("10000");
    private static final BigDecimal OKU = new BigDecimal("100000000");
    private static final BigDecimal MAX = new BigDecimal("1000000000000");

    private Money() {
    }

    /** 正の金額だけを受け付ける。読めなければ CompanyException。 */
    public static BigDecimal parse(String text) {
        if (text == null) {
            throw new CompanyException("金額を指定してください。");
        }
        String t = text.trim().replace(",", "").replace("，", "").replace("円", "");
        BigDecimal unit = BigDecimal.ONE;
        if (t.endsWith("億")) {
            unit = OKU;
            t = t.substring(0, t.length() - 1);
        } else if (t.endsWith("万")) {
            unit = MAN;
            t = t.substring(0, t.length() - 1);
        } else if (t.endsWith("k") || t.endsWith("K")) {
            unit = new BigDecimal("1000");
            t = t.substring(0, t.length() - 1);
        }
        BigDecimal v;
        try {
            v = new BigDecimal(t).multiply(unit).setScale(2, RoundingMode.DOWN);
        } catch (NumberFormatException e) {
            throw new CompanyException("金額が読めません: " + text);
        }
        if (v.signum() <= 0) {
            throw new CompanyException("金額は 0 より大きくしてください。");
        }
        if (v.compareTo(MAX) > 0) {
            throw new CompanyException("金額が大きすぎます。");
        }
        return v;
    }

    public static String format(BigDecimal v) {
        if (v == null) {
            return "0";
        }
        DecimalFormat f = new DecimalFormat(v.stripTrailingZeros().scale() > 0 ? "#,##0.00" : "#,##0");
        return f.format(v);
    }
}
