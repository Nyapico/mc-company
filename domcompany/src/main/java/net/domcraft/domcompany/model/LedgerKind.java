package net.domcraft.domcompany.model;

/** 会社口座の取引の種類。 */
public enum LedgerKind {
    FOUND("設立（資本金）"),
    DEPOSIT("入金"),
    WITHDRAW("出金"),
    REFUND("払い戻し"),
    FEE("維持費"),
    LEVELUP("昇格費"),
    TYPE_CHANGE("会社の形の変更"),
    INDUSTRY_CHANGE("業種の変更"),
    LIQUIDATION("清算"),
    ADMIN("運営による修正"),
    // 第2段
    SALARY("給与"),
    BONUS("賞与"),
    BUYBACK("買い取り"),
    SALE("ショップの売上"),
    // 第3段
    DIVIDEND_OUT("配当の支払い"),
    DIVIDEND_IN("配当の受け取り"),
    SHARE_BUY("株の購入"),
    SHARE_SALE("株の売却"),
    ISSUE("新株発行（増資）"),
    CAPITAL_REDUCTION("減資"),
    GROUP_OUT("グループへの送金"),
    GROUP_IN("グループからの入金"),
    SUBSIDIARY("子会社の設立"),
    FINE("課徴金"),
    // 第4段
    TOB("公開買付"),
    CUSTOMER_DEPOSIT("預金の受け入れ"),
    CUSTOMER_WITHDRAW("預金の払い戻し"),
    INTEREST("預金の利息"),
    LOAN_COLLATERAL("担保の受け取り"),
    LOAN_RECOVERY("貸し倒れの回収"),
    LOAN_OUT("貸付"),
    LOAN_IN("借入"),
    LOAN_REPAY_IN("返済の受け取り"),
    LOAN_REPAY_OUT("返済"),
    REQUEST_REWARD("依頼の報酬"),
    REQUEST_PAY("依頼の報酬の支払い"),
    RENT_IN("家賃の受け取り"),
    LEASE_RENT("土地の地代"),
    PURCHASE("発注の代金の預け入れ"),
    PURCHASE_REFUND("発注の代金の戻り"),
    ORDER_SALE("受注の売上");

    private final String label;

    LedgerKind(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
