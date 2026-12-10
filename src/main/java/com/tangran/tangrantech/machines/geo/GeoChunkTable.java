package com.tangran.tangrantech.machines.geo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;

/**
 * 按区块生成「GEO 矿脉储量表」—— 确定性算法。
 *
 * <h2>为什么必须是确定性的</h2>
 * <p>同一个区块，谁来探测、探测几次，结果都必须一样；否则玩家可以反复探测刷出想要的资源。
 * 做法是把「世界种子 + 区块坐标」混成一个种子喂给 {@link Random}，整个抽取过程只用它 ——
 * 不掺时间、玩家、机器状态。</p>
 *
 * <pre>
 * seed = worldSeed ⊕ (chunkX × 341873128712) ⊕ (chunkZ × 132897987541)
 * </pre>
 *
 * <p>这两个魔数取自 Minecraft 自己的区块种子混合（{@code ChunkPos} 用同一对常量），
 * 相邻区块的种子差异极大，不会出现「往东走一格资源几乎不变」。</p>
 *
 * <h2>每种的储量怎么来（对齐 RSC / Slimefun GEO）</h2>
 * <ol>
 *   <li>该资源在这个维度 / 生物群系档位下的基数 = {@code supply[维度].{plains|ocean|others}}；</li>
 *   <li>基数为 0 → 这个区块没有它；</li>
 *   <li>否则储量 = {@code 基数 ± max_deviation}，下限 0。</li>
 * </ol>
 *
 * <p>生物群系取<b>区块中心方块</b>的生物群系（区块内可能跨群系，但一个区块只记一份表，
 * 取中心是最不容易偏的近似）。</p>
 */
public final class GeoChunkTable {

    /** 一条探测结果。 */
    public record Deposit(GeoResource resource, int amount) {}

    /** 一个区块的完整储量表。 */
    public record Table(String world, int chunkX, int chunkZ, String worldType,
                        String biomeKind, List<Deposit> deposits) {

        public boolean isEmpty() {
            return deposits.isEmpty();
        }

        public int total() {
            int sum = 0;
            for (Deposit d : deposits) sum += d.amount();
            return sum;
        }

        /** 按资源 id 找储量；没有返回 0。 */
        public int amountOf(String resourceId) {
            if (resourceId == null) return 0;
            for (Deposit d : deposits) {
                if (d.resource().id().equalsIgnoreCase(resourceId)) return d.amount();
            }
            return 0;
        }
    }

    private GeoChunkTable() {}

    /** 区块坐标 → 确定性种子。 */
    public static long seedOf(World world, int chunkX, int chunkZ) {
        long base = world == null ? 0L : world.getSeed();
        return base ^ ((long) chunkX * 341873128712L) ^ ((long) chunkZ * 132897987541L);
    }

    /**
     * 区块的环境上下文：{@code [维度档, 群系档]}。
     *
     * <p>群系取<b>区块中心方块</b>的生物群系（区块内可能跨群系，但一个区块只记一份表，
     * 取中心是最不容易偏的近似）。数据库化生成与确定性算法共用这一个口径。</p>
     */
    public static String[] contextOf(World world, int chunkX, int chunkZ) {
        String worldType = GeoResource.worldTypeOf(world);
        int centerX = (chunkX << 4) + 8;
        int centerZ = (chunkZ << 4) + 8;
        Biome biome = null;
        try {
            int sampleY = Math.max(world.getMinHeight() + 1,
                    Math.min(world.getMaxHeight() - 2, 64));
            biome = world.getBiome(centerX, sampleY, centerZ);
        } catch (Throwable ignored) {
            // 拿不到就按 others 处理
        }
        return new String[]{worldType, GeoResource.biomeKindOf(biome)};
    }

    /** 生成某个区块的储量表（确定性算法，现作 {@link GeoDeposits} 库不可用时的降级路径）。 */
    public static Table forChunk(World world, int chunkX, int chunkZ) {
        List<GeoResource> pool = GeoResourcesLoader.minerable();
        if (world == null || pool.isEmpty()) {
            return new Table(world == null ? "?" : world.getName(), chunkX, chunkZ,
                    "normal", "others", List.of());
        }

        String[] ctx = contextOf(world, chunkX, chunkZ);
        String worldType = ctx[0];
        String biomeKind = ctx[1];

        Random rng = new Random(seedOf(world, chunkX, chunkZ));
        List<Deposit> deposits = new ArrayList<>();

        // 按 yml 顺序遍历（展示顺序稳定），逐个算储量
        for (GeoResource r : pool) {
            int base = r.baseAt(worldType, biomeKind);
            if (base <= 0) continue;
            int amount = r.rollAmount(base, rng);
            if (amount <= 0) continue;
            deposits.add(new Deposit(r, amount));
        }

        // 储量降序（玩家最关心的在前）
        deposits.sort((a, b) -> Integer.compare(b.amount(), a.amount()));
        return new Table(world.getName(), chunkX, chunkZ, worldType, biomeKind, List.copyOf(deposits));
    }

    /** 按方块位置取所在区块的储量表。 */
    public static Table forLocation(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return new Table("?", 0, 0, "normal", "others", List.of());
        }
        return forChunk(loc.getWorld(), loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
    }

    /** 储量表压成一行（聊天/日志用）。 */
    public static String describe(Table table) {
        if (table == null || table.isEmpty()) return "§7（无矿脉）";
        StringBuilder sb = new StringBuilder();
        for (Deposit d : table.deposits()) {
            if (sb.length() > 0) sb.append("§7, ");
            sb.append("§f").append(d.resource().name()).append(" §7× §e").append(d.amount());
        }
        return sb.toString();
    }

    /** 资源 id → 储量 的视图（开凿者扣减用）。 */
    public static Map<String, Integer> asMap(Table table) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (table == null) return out;
        for (Deposit d : table.deposits()) out.put(d.resource().id(), d.amount());
        return out;
    }

    /** 按 id 取资源定义（探测结果之外也能用）。 */
    public static GeoResource resourceOf(String resourceId) {
        return GeoResourcesLoader.get(resourceId);
    }

    /** 维度 / 生物群系档位的一行描述（界面上展示「为什么有这些矿」）。 */
    public static String describeContext(Table table) {
        if (table == null) return "§7?";
        String biome = switch (table.biomeKind()) {
            case "plains" -> "平原";
            case "ocean" -> "海洋";
            default -> "其它";
        };
        String world = switch (table.worldType()) {
            case "nether" -> "下界";
            case "the_end" -> "末地";
            default -> "主世界";
        };
        return "§7" + world + " · " + biome;
    }
}
