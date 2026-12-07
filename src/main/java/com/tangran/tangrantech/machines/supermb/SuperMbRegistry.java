package com.tangran.tangrantech.machines.supermb;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.inventory.ItemStack;

/**
 * 「大型合成结构」（{@code super_mb_machine.yml}）的卫星坐标索引。
 *
 * <h2>它只记「坐标 → 类型」</h2>
 * <p>输入槽位<b>不</b>存在这里 —— 需要时从方块反查 {@link SuperMbSatellite} 实例拿
 * （{@code BlockStorage.check(block)} 返回的正是注册期 new 出来的那个对象）。
 * 这样表里的数据永远不会和机器定义脱节。</p>
 *
 * <h2>为什么用索引而不是每 tick 扫描</h2>
 * <p>核心每次 tick 都要知道「周围有哪些卫星、各是什么类型」。半径 12 的球体约 9000 格，
 * 每 tick 扫一遍直接把 TPS 打没。索引由核心按「距上次扫描超过 N 秒且卫星数不足」时
 * 才刷新一次（{@link #lazyScan}）。</p>
 */
public final class SuperMbRegistry {

    /** 一条卫星记录：类型 + 坐标。 */
    public record Sat(String type, String world, int x, int y, int z) {

        public Location location() {
            World w = Bukkit.getWorld(world);
            return w == null ? null : new Location(w, x, y, z);
        }
    }

    /** key = world:x:y:z */
    private static final Map<String, Sat> SATELLITES = new ConcurrentHashMap<>();

    private SuperMbRegistry() {}

    private static String key(String world, int x, int y, int z) {
        return world + ":" + x + ":" + y + ":" + z;
    }

    private static String key(Location loc) {
        if (loc == null || loc.getWorld() == null) return null;
        return key(loc.getWorld().getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
    }

    /** 手动登记（调试 / 饱和扫描用）。 */
    public static void register(Block core, String type) {
        if (core == null || type == null || core.getWorld() == null) return;
        SATELLITES.put(key(core.getWorld().getName(), core.getX(), core.getY(), core.getZ()),
                new Sat(type.toLowerCase(Locale.ROOT), core.getWorld().getName(),
                        core.getX(), core.getY(), core.getZ()));
    }

    /** 注销（方块被拆时由核心的惰性校验兜底，这里给显式清理用）。 */
    public static void unregister(Location coreLoc) {
        String k = key(coreLoc);
        if (k != null) SATELLITES.remove(k);
    }

    // ==================================================================
    // 卫星 → 主体 绑定
    // ==================================================================

    /**
     * 卫星坐标 → 它所属主体的坐标。
     *
     * <p>「不管卫星怎么放，结构都要和配置一致」的唯一可靠做法：
     * 卫星的朝向**不来自它自己**，而是从主体继承。绑定由主体在解析
     * {@code satellite_slots} 时写入（见 {@code SuperMbCore.satellitePieces}）。</p>
     */
    private static final Map<String, Location> SAT_TO_CORE = new ConcurrentHashMap<>();

    /** 把某台卫星绑到主体上（主体解析槽位时调用，幂等）。 */
    public static void bindSatellite(Location satLoc, Location coreLoc) {
        String k = key(satLoc);
        if (k == null || coreLoc == null) return;
        SAT_TO_CORE.put(k, coreLoc.clone());
    }

    /** 该位置若是一台已绑定的卫星，返回它所属主体；否则 null。 */
    public static Location coreOfSatellite(Location satLoc) {
        String k = key(satLoc);
        return k == null ? null : SAT_TO_CORE.get(k);
    }

    /**
     * 这个位置的机器该用哪个朝向。
     *
     * <p>是卫星就用**主体**的朝向（卫星自己怎么放都无所谓）；
     * 不是卫星（主体本身 / 独立放置）就用自己的。</p>
     */
    public static com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir
    effectiveDir(Location loc) {
        Location core = coreOfSatellite(loc);
        Location source = core != null ? core : loc;
        return com.tangran.tangrantech.machines.superblock.SuperStructure.dirOf(source);
    }

    /** 清空全部条目（插件卸载时调用）。 */
    public static void clearBindings() {
        SAT_TO_CORE.clear();
    }

    /** 当前索引条目数（诊断用）。 */
    public static int size() {
        return SATELLITES.size();
    }

    /** 清空（插件卸载 / 重载用）。 */
    public static void clear() {
        SATELLITES.clear();
    }

    /** 半径内的卫星类型分布：type（小写） → 个数。 */
    public static Map<String, Integer> countNear(Location center, int radius) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Sat sat : listNear(center, radius)) out.merge(sat.type(), 1, Integer::sum);
        return out;
    }

    /** 半径内的全部卫星（欧氏距离，含端点）。 */
    public static List<Sat> listNear(Location center, int radius) {
        List<Sat> out = new ArrayList<>();
        if (center == null || center.getWorld() == null) return out;
        String world = center.getWorld().getName();
        int r2 = radius * radius;
        for (Sat sat : SATELLITES.values()) {
            if (!world.equals(sat.world())) continue;
            int dx = sat.x() - center.getBlockX();
            int dy = sat.y() - center.getBlockY();
            int dz = sat.z() - center.getBlockZ();
            if (dx * dx + dy * dy + dz * dz > r2) continue;
            // 方块可能被 /setblock、区块编辑等方式拆掉而没走破坏事件 → 顺手校验并清理
            if (!stillThere(sat)) {
                SATELLITES.remove(key(sat.world(), sat.x(), sat.y(), sat.z()));
                continue;
            }
            out.add(sat);
        }
        return out;
    }

    /** 方块上是否还挂着 Slimefun 机器（id 还在）。 */
    private static boolean stillThere(Sat sat) {
        Location loc = sat.location();
        if (loc == null) return false;
        try {
            String id = BlockStorage.checkID(loc.getBlock());
            return id != null && !id.isBlank();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 取一台卫星的 BlockMenu（菜单没建出来时返回 null）。 */
    public static BlockMenu menuOf(Sat sat) {
        Location loc = sat.location();
        if (loc == null) return null;
        try {
            return BlockStorage.getInventory(loc);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 取方块上的卫星实例（拿不到返回 null）。 */
    public static SuperMbSatellite satelliteAt(Location loc) {
        if (loc == null) return null;
        try {
            var sf = BlockStorage.check(loc.getBlock());
            if (sf instanceof SuperMbSatellite sat) return sat;
        } catch (Throwable ignored) {
            // 不是机器
        }
        return null;
    }

    /** 读一台卫星某个输入槽的物品（拿不到返回 null）。 */
    public static ItemStack peek(Sat sat, int slot) {
        BlockMenu menu = menuOf(sat);
        return menu == null ? null : menu.getItemInSlot(slot);
    }

    /**
     * 惰性扫描：把一个区域里已放置但没登记的卫星补进索引。
     *
     * <p>{@code probe} 由调用方提供 —— 把方块翻译成「卫星类型」，认不出来返回 null。
     * 这样 Registry 不需要认识 SlimefunItem 的继承关系。</p>
     *
     * @return 本次补登记的数量
     */
    public static int lazyScan(Location center, int radius,
                               java.util.function.Function<Block, String> probe) {
        if (center == null || center.getWorld() == null || probe == null) return 0;
        World world = center.getWorld();
        int r = Math.max(1, Math.min(32, radius));      // 上限 32，防止 radius 写大了卡服
        int added = 0;
        for (int x = -r; x <= r; x++) {
            for (int y = -r; y <= r; y++) {
                for (int z = -r; z <= r; z++) {
                    if (x * x + y * y + z * z > r * r) continue;      // 球形
                    Block b = world.getBlockAt(center.getBlockX() + x,
                            center.getBlockY() + y, center.getBlockZ() + z);
                    String type;
                    try {
                        type = probe.apply(b);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    if (type == null) continue;
                    String k = key(b.getWorld().getName(), b.getX(), b.getY(), b.getZ());
                    if (SATELLITES.containsKey(k)) continue;
                    SATELLITES.put(k, new Sat(type.toLowerCase(Locale.ROOT),
                            b.getWorld().getName(), b.getX(), b.getY(), b.getZ()));
                    added++;
                }
            }
        }
        return added;
    }
}
