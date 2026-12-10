package com.tangran.tangrantech.machines.geo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * 区块地理资源的<b>数据库化账本</b>：储量在「地形探测器首次打开」时随机生成并落库
 * （{@code probe_index.db} 的 {@code deposit_chunks / deposits} 表），之后探测界面与
 * 开凿者的开采全部读这份库——生成一次，永久一致。
 *
 * <h2>为什么从确定性算法改为入库</h2>
 * <p>旧实现按「世界种子 + 区块坐标」确定性现算，谁探测结果都一样、也不需要存储；
 * 但它同时意味着储量是「算出来的」而不是「账本上的」。改为首次探测时随机生成、
 * 落库后只读账本，规则更直观：探测 = 建账，开采 = 销账，库存清零 = 采完。</p>
 *
 * <h2>生成规则（沿用 geo_resources.yml 的供给量体系）</h2>
 * <p>每种可开采资源按 {@code 供给基数 ± 最大偏差} 掷一次，≤0 不入账。
 * 基数仍由维度 / 生物群系档位决定（{@link GeoChunkTable#contextOf}），
 * 只是掷骰不再绑种子——同一区块生成一次后不再变化（在库里），重开探测器不会刷新。</p>
 *
 * <h2>降级</h2>
 * <p>{@code probe_index.db} 打不开时退回旧的确定性算法 {@link GeoChunkTable}：
 * 探测 / 开采照常工作（与升级前行为一致），只是不入库。</p>
 */
public final class GeoDeposits {

    private GeoDeposits() {}

    /**
     * 确保区块储量已生成并入库，返回储量表。
     *
     * <p><b>生成触发点：玩家右键打开地形探测器</b>（{@code TerrainProbeScript.handleUse}）。
     * 已生成过（含「天然无矿」的区块）直接读库返回，绝不重掷。</p>
     */
    public static GeoChunkTable.Table ensure(Location loc) {
        World w = loc == null ? null : loc.getWorld();
        if (w == null) return GeoChunkTable.forLocation(loc);
        int cx = loc.getBlockX() >> 4;
        int cz = loc.getBlockZ() >> 4;

        if (!ProbeIndex.available()) return GeoChunkTable.forChunk(w, cx, cz);   // 降级
        if (ProbeIndex.hasChunkDeposits(w.getName(), cx, cz)) return loadTable(w, cx, cz);

        Map<String, Integer> gen = rollChunk(w, cx, cz);
        ProbeIndex.storeDeposits(w.getName(), cx, cz, gen);
        return loadTable(w, cx, cz);   // 从库里回读，保证「界面显示 = 真正落库的」
    }

    /**
     * 只读某区块的已入库储量；区块还没探测过返回空表（界面显示「未探测」）。
     *
     * <p>库不可用时退回确定性算法，保持探测 / 开采不中断（与升级前行为一致）。</p>
     */
    public static GeoChunkTable.Table read(Location loc) {
        World w = loc == null ? null : loc.getWorld();
        if (w == null) return GeoChunkTable.forLocation(loc);
        int cx = loc.getBlockX() >> 4;
        int cz = loc.getBlockZ() >> 4;

        if (!ProbeIndex.available()) return GeoChunkTable.forChunk(w, cx, cz);   // 降级
        if (!ProbeIndex.hasChunkDeposits(w.getName(), cx, cz)) return emptyTable(w, cx, cz);
        return loadTable(w, cx, cz);
    }

    /** 该区块是否已完成探测（有入库储量；天然无矿的区块同样算「已探测」）。 */
    public static boolean probed(Location loc) {
        World w = loc == null ? null : loc.getWorld();
        if (w == null || !ProbeIndex.available()) return false;
        return ProbeIndex.hasChunkDeposits(w.getName(), loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
    }

    // ------------------------------------------------------------------
    // 生成
    // ------------------------------------------------------------------

    /** 给区块掷一份原始储量（沿用供给量体系：基数 ± 偏差，≤0 不入账）。 */
    private static LinkedHashMap<String, Integer> rollChunk(World w, int cx, int cz) {
        LinkedHashMap<String, Integer> out = new LinkedHashMap<>();
        List<GeoResource> pool = GeoResourcesLoader.minerable();
        if (pool.isEmpty()) return out;

        String[] ctx = GeoChunkTable.contextOf(w, cx, cz);
        Random rng = new Random();   // 随机生成：不绑种子，生成一次后靠库保持稳定
        for (GeoResource r : pool) {
            int base = r.baseAt(ctx[0], ctx[1]);
            if (base <= 0) continue;
            int amount = r.rollAmount(base, rng);
            if (amount <= 0) continue;
            out.put(r.id(), amount);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 装载
    // ------------------------------------------------------------------

    /** 库里的储量行 → 展示用 Table（资源定义已删的行跳过）。 */
    private static GeoChunkTable.Table loadTable(World w, int cx, int cz) {
        Map<String, Integer> rows = ProbeIndex.loadDeposits(w.getName(), cx, cz);
        String[] ctx = GeoChunkTable.contextOf(w, cx, cz);

        List<GeoChunkTable.Deposit> deposits = new ArrayList<>();
        for (Map.Entry<String, Integer> en : rows.entrySet()) {
            GeoResource r = GeoResourcesLoader.get(en.getKey());
            if (r == null) continue;          // 资源定义被删：残留行不可见也不可采
            deposits.add(new GeoChunkTable.Deposit(r, en.getValue()));
        }
        // loadDeposits 已按储量降序；资源定义缺失会造成顺序抖动，保险再排一次
        deposits.sort((a, b) -> Integer.compare(b.amount(), a.amount()));
        return new GeoChunkTable.Table(w.getName(), cx, cz, ctx[0], ctx[1], List.copyOf(deposits));
    }

    /** 空 Table（保持维度 / 群系上下文，界面显示「未探测」用）。 */
    private static GeoChunkTable.Table emptyTable(World w, int cx, int cz) {
        String[] ctx = GeoChunkTable.contextOf(w, cx, cz);
        return new GeoChunkTable.Table(w.getName(), cx, cz, ctx[0], ctx[1], List.of());
    }
}
