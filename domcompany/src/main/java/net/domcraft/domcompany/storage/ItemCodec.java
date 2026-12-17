package net.domcraft.domcompany.storage;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * ItemStack ⇔ byte[]（DomEnderChest と同じ方式）。
 *
 * <p>Paper の serializeItemsAsBytes を使う。DataVersion が埋まるので MC の版が上がっても読める。
 * 読めなかったら例外を投げる。黙って空を返すと、空の倉庫を見せたうえで閉じたときに空で上書きしてしまう。
 */
public final class ItemCodec {

    /** 1つの品と、その個数。倉庫の出し入れの集計に使う。 */
    public record Count(ItemStack template, int amount) {
    }

    private ItemCodec() {
    }

    public static byte[] encode(ItemStack[] items) {
        ItemStack[] normalized = new ItemStack[items.length];
        boolean anything = false;
        for (int i = 0; i < items.length; i++) {
            ItemStack it = items[i];
            if (empty(it)) {
                normalized[i] = new ItemStack(Material.AIR);
            } else {
                normalized[i] = it.clone();
                anything = true;
            }
        }
        return anything ? ItemStack.serializeItemsAsBytes(normalized) : null;
    }

    public static ItemStack[] decode(byte[] blob, int size) {
        ItemStack[] out = new ItemStack[size];
        if (blob == null || blob.length == 0) {
            return out;
        }
        ItemStack[] read = ItemStack.deserializeItemsFromBytes(blob);
        for (int i = 0; i < size && i < read.length; i++) {
            if (!empty(read[i])) {
                out[i] = read[i];
            }
        }
        return out;
    }

    public static byte[] encodeOne(ItemStack item) {
        ItemStack one = item.clone();
        one.setAmount(1);
        return one.serializeAsBytes();
    }

    public static ItemStack decodeOne(byte[] blob) {
        return ItemStack.deserializeBytes(blob);
    }

    public static boolean empty(ItemStack it) {
        return it == null || it.getType() == Material.AIR || it.getAmount() <= 0;
    }

    /** 同じ品（isSimilar）ごとに数える。カスタムアイテムは PDC まで比べる。 */
    public static List<Count> count(ItemStack[] items) {
        List<ItemStack> keys = new ArrayList<>();
        List<Integer> amounts = new ArrayList<>();
        for (ItemStack it : items) {
            if (empty(it)) {
                continue;
            }
            int idx = -1;
            for (int i = 0; i < keys.size(); i++) {
                if (keys.get(i).isSimilar(it)) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                ItemStack k = it.clone();
                k.setAmount(1);
                keys.add(k);
                amounts.add(it.getAmount());
            } else {
                amounts.set(idx, amounts.get(idx) + it.getAmount());
            }
        }
        List<Count> out = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            out.add(new Count(keys.get(i), amounts.get(i)));
        }
        return out;
    }

    /** before → after で増えた品（正）と減った品（負）。 */
    public static List<Count> diff(ItemStack[] before, ItemStack[] after) {
        List<Count> a = count(before);
        List<Count> b = count(after);
        List<Count> out = new ArrayList<>();
        for (Count cb : b) {
            int was = 0;
            for (Count ca : a) {
                if (ca.template().isSimilar(cb.template())) {
                    was = ca.amount();
                }
            }
            if (cb.amount() != was) {
                out.add(new Count(cb.template(), cb.amount() - was));
            }
        }
        for (Count ca : a) {
            boolean still = false;
            for (Count cb : b) {
                if (cb.template().isSimilar(ca.template())) {
                    still = true;
                }
            }
            if (!still) {
                out.add(new Count(ca.template(), -ca.amount()));
            }
        }
        return out;
    }

    /** ログ用の短い名前（表示名があればそれ、なければ素材名）。 */
    @SuppressWarnings("deprecation")
    public static String describe(ItemStack it) {
        ItemMeta meta = it.getItemMeta();
        String name = meta != null && meta.hasDisplayName() ? meta.getDisplayName().replaceAll("§.", "") : it.getType().name();
        return CompanyStorage.trim(name, 100);
    }

    /**
     * items に stack を入れられるだけ入れる（同じ品に積んでから空き枠へ）。入らなかった個数を返す。
     * items は書き換わる。
     */
    public static int insert(ItemStack[] items, ItemStack stack) {
        int left = stack.getAmount();
        int max = stack.getMaxStackSize();
        for (int i = 0; i < items.length && left > 0; i++) {
            ItemStack it = items[i];
            if (!empty(it) && it.isSimilar(stack) && it.getAmount() < max) {
                int add = Math.min(left, max - it.getAmount());
                it.setAmount(it.getAmount() + add);
                left -= add;
            }
        }
        for (int i = 0; i < items.length && left > 0; i++) {
            if (empty(items[i])) {
                ItemStack put = stack.clone();
                int add = Math.min(left, max);
                put.setAmount(add);
                items[i] = put;
                left -= add;
            }
        }
        return left;
    }
}
