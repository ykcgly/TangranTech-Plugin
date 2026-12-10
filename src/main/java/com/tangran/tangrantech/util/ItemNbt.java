package com.tangran.tangrantech.util;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import org.bukkit.inventory.ItemStack;

/**
 * 物品「完整组件」序列化工具。
 *
 * <p><b>为什么需要它</b>：终刻合成台早期只按 {@code kind + id} 记录物品（{@code sf + 粘液id}
 * 或 {@code mc + 材质名}），还原时用模板物品或 {@code new ItemStack(material)} 现造。这条路径
 * 会把附魔、lore、CustomModelData、PDC、属性修饰符、耐久、药水效果、容器内容全部抹掉：
 * 玩家把一把「锋利 V 的钻石剑」放进材料区，关界面再打开就变成白板剑。</p>
 *
 * <p>这里用 Paper 1.20.5+ 的 {@link ItemStack#serializeAsBytes()} /
 * {@link ItemStack#deserializeBytes(byte[])} 做全组件往返：字节里包含完整的
 * {@code DataComponents}，任何一处不同都会体现在字节上。</p>
 *
 * <p><b>数量归一</b>：{@link #bytesOf(ItemStack)} 在序列化前把数量固定成 1。否则「同一物品
 * 的 1 个和 64 个」会算出不同字节，配方匹配永远失败。</p>
 *
 * <p>与储物空间的关系：{@code StorageSpaceScript} 内有一份等价的私有实现（分桶指纹），
 * 那份代码已经稳定运行，这里不回头改它；新代码统一走本类，避免第三份重复。</p>
 */
public final class ItemNbt {

    private ItemNbt() {}

    /**
     * 物品的完整字节（数量归一成 1）。
     *
     * <p>返回 {@code null} 表示无法序列化（空气、空指针、平台不支持），调用方应退化到
     * 「按 id 现造白板」的老路径。</p>
     */
    public static byte[] bytesOf(ItemStack item) {
        if (item == null) return null;
        try {
            if (item.getType().isAir()) return null;
            ItemStack copy = item.clone();
            copy.setAmount(1);
            return copy.serializeAsBytes();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 物品完整字节的 Base64 文本（写进 JSON 用）。无法序列化返回 {@code null}。 */
    public static String base64Of(ItemStack item) {
        byte[] raw = bytesOf(item);
        if (raw == null) return null;
        try {
            return Base64.getEncoder().encodeToString(raw);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 从 Base64 文本还原物品（数量固定为 1，调用方按需 {@code setAmount}）。
     *
     * <p>返回 {@code null} 表示还原失败（Base64 损坏、组件不兼容、跨版本物品消失），
     * 调用方应退化到白板路径而不是丢东西。</p>
     */
    public static ItemStack fromBase64(String base64) {
        if (base64 == null || base64.isBlank()) return null;
        try {
            byte[] raw = Base64.getDecoder().decode(base64.trim());
            ItemStack it = ItemStack.deserializeBytes(raw);
            if (it == null || it.getType().isAir()) return null;
            it.setAmount(1);
            return it;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 字节指纹（SHA-1 前 12 位十六进制）。
     *
     * <p>用于日志与「同款判定」，不要把指纹当唯一标识长期存盘——序列化字节里可能含平台
     * 相关的键序，跨服务端版本重算会变。</p>
     */
    public static String fingerprint(byte[] raw) {
        if (raw == null) return "000000000000";
        try {
            byte[] dig = MessageDigest.getInstance("SHA-1").digest(raw);
            StringBuilder sb = new StringBuilder(12);
            // byte 有符号，必须先 & 0xff 再格式化，否则 -1 会格式成 8 个 f
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", dig[i] & 0xff));
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString(Arrays.hashCode(raw));
        }
    }

    /**
     * 两个物品的完整组件是否一致（数量不参与比较）。
     *
     * <p>任一方无法序列化时返回 {@code false}——宁可让调用方走「不匹配」分支，
     * 也不要在拿不准的时候放行。</p>
     */
    public static boolean sameBytes(ItemStack a, ItemStack b) {
        byte[] rawA = bytesOf(a);
        byte[] rawB = bytesOf(b);
        if (rawA == null || rawB == null) return false;
        return Arrays.equals(rawA, rawB);
    }

    /**
     * {@code a} 是否比「同 id 的白板物品」多带了数据（附魔 / lore / PDC / 耐久…）。
     *
     * <p>编译器用它决定要不要把整份字节写进配方：白板材料不存 nbt，配方体积才能保持原样。</p>
     */
    public static boolean hasData(ItemStack a, ItemStack blank) {
        if (blank == null) return true;
        return !sameBytes(a, blank);
    }
}
