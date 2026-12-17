package net.domcraft.domcompany.model;

import java.util.UUID;

/** 猶予つきの重大操作。 */
public record PendingAction(
        long id,
        long companyId,
        Kind kind,
        String payload,
        UUID requestedBy,
        long requestedAt,
        long executeAt,
        Status status,
        UUID resolvedBy,
        String note) {

    public enum Kind {
        DISBAND("解散"),
        TRANSFER_PRESIDENT("社長の交代"),
        APPOINT_VICE("副社長の任命"),
        DISMISS_VICE("副社長の解任"),
        LARGE_WITHDRAW("大口出金"),
        BONUS("賞与"),
        DIVIDEND("配当"),
        ISSUE("新株発行"),
        SPLIT("株式分割"),
        STOCK_ACCEPT("会社による株の購入"),
        ORDER_BUY("会社の買い注文"),
        TOB_LAUNCH("会社による公開買付"),
        SUBSIDIARY_CREATE("子会社の設立"),
        GROUP_TRANSFER("グループ内の送金"),
        OFFERING("公募（新株の売り出し）");

        private final String label;

        Kind(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public enum Status {
        PENDING, DONE, CANCELLED, FAILED
    }
}
