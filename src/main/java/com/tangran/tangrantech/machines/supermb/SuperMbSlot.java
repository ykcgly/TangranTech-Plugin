package com.tangran.tangrantech.machines.supermb;

import com.tangran.tangrantech.machines.superblock.SuperBlocks;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;

/**
 * 一个<b>卫星槽位</b>：在核心的某个固定相对位置，必须站着某一类卫星结构。
 *
 * <h2>为什么要「相对位置」而不是「半径内数量」</h2>
 * <p>半径搜索只保证「附近有 N 台火属卫星」，玩家可以把它们随手堆在核心旁边任何地方 ——
 * 这对「多方块结构」的观感是灾难：机器长得对不对完全看玩家心情。</p>
 *
 * <p>用槽位偏移就能锁死布局：火属卫星必须在核心正北 5 格、水属卫星在正西 5 格。
 * 偏移以<b>核心摆放时的朝向</b>为基准旋转（{@link SuperBlocks.Dir#rx}/{@link SuperBlocks.Dir#rz}），
 * 所以整台机器转个方向搭，卫星位置跟着转，不用重新配 yml。</p>
 *
 * <h2>yml 写法</h2>
 * <pre>
 * satellite_slots:
 *   fire:                       # 槽位名 —— 配方里的 requires 用这个名字
 *     id: TR_SMB_SAT_FIRE       # 该位置必须是哪种卫星
 *     offset: [5, 0, 0]         # 基准朝向下相对核心的 dx, dy, dz
 *     formed: true              # 是否还要求该卫星结构完整成形（默认 true）
 *   water:
 *     id: TR_SMB_SAT_WATER
 *     offset: [-5, 0, 0]
 * </pre>
 *
 * <p>偏移用的是<b>卫星核心方块</b>相对<b>核心方块</b>的位置，不是结构外框。</p>
 */
public record SuperMbSlot(String name, String satelliteId, int dx, int dy, int dz, boolean requireFormed) {

    /** 解析核心 yml 的 {@code satellite_slots} 段；没配返回空表。 */
    public static Map<String, SuperMbSlot> parseAll(ConfigurationSection sec) {
        Map<String, SuperMbSlot> out = new LinkedHashMap<>();
        if (sec == null) return out;
        for (String rawName : sec.getKeys(false)) {
            ConfigurationSection c = sec.getConfigurationSection(rawName);
            if (c == null) continue;
            String id = c.getString("id");
            if (id == null || id.isBlank()) continue;

            java.util.List<Integer> off = c.getIntegerList("offset");
            int dx = off.size() > 0 ? off.get(0) : 0;
            int dy = off.size() > 1 ? off.get(1) : 0;
            int dz = off.size() > 2 ? off.get(2) : 0;

            out.put(rawName.toLowerCase(Locale.ROOT), new SuperMbSlot(
                    rawName.toLowerCase(Locale.ROOT), id.toUpperCase(Locale.ROOT),
                    dx, dy, dz, c.getBoolean("formed", true)));
        }
        return out;
    }

    /**
     * 该槽位在世界里的实际坐标（按核心朝向旋转）。
     *
     * <p>旋转口径与 {@code SuperStructure} 完全一致：yml 里写的是基准朝向 NORTH 下的偏移，
     * 实际朝向由核心方块持久化的 {@code TTHorizonDirection} 决定。</p>
     */
    /**
     * 槽位的世界坐标。
     *
     * <p><b>注意 {@code dir} 必须已经是「换算过的旋转步数」</b> ——
     * 也就是 {@code structureModel.effective(机器实际朝向)} 的结果。
     * offset 是基准朝向下写的，和结构坐标一样要减掉 baseDir。
     * 直接传 {@code dirOf(核心)} 会少转一个 baseDir 的量，卫星就会落到错的位置。</p>
     */
    public Location resolve(Location core, SuperBlocks.Dir dir) {
        SuperBlocks.Dir d = dir == null ? SuperBlocks.Dir.NORTH : dir;
        int wx = d.rx(dx, dy, dz);
        int wz = d.rz(dx, dy, dz);
        return new Location(core.getWorld(),
                core.getBlockX() + wx, core.getBlockY() + dy, core.getBlockZ() + wz);
    }

    /**
     * 该槽位当前是否满足（方块上是正确的那台卫星，必要时还要求结构成形）。
     *
     * <p>注意比对的是卫星<b>物品 id</b>（如 {@code TR_KZZYL}），不是它的
     * {@code type}（{@code stress}）—— {@code satellite_slots.id} 里写的就是物品 id，
     * 早期实现误用 {@code getSatelliteType()} 比对，导致槽位永远不满足。</p>
     */
    public boolean satisfied(Location core, SuperBlocks.Dir dir) {
        Location expected = resolve(core, dir);
        if (expected.getWorld() == null) return false;
        Block block = expected.getBlock();
        SuperMbSatellite sat = SuperMbRegistry.satelliteAt(expected);
        if (sat == null) return false;
        if (!sat.getId().equalsIgnoreCase(satelliteId)) return false;
        if (!requireFormed) return true;
        return sat.isFormed(block);
    }

    /** 期望坐标的简短描述（诊断/提示用）。 */
    public String describe(Location core, SuperBlocks.Dir dir) {
        Location l = resolve(core, dir);
        return name + "@" + l.getBlockX() + "," + l.getBlockY() + "," + l.getBlockZ();
    }
}
