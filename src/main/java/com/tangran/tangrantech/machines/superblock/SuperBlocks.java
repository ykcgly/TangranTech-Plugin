package com.tangran.tangrantech.machines.superblock;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.TTSuperMultiBlockMachine;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.libraries.dough.protection.Interaction;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.Material;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.TextDisplay;
import java.util.ArrayList;
import org.bukkit.entity.Player;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.CauldronLevelChangeEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.block.TNTPrimeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Consumer;

/**
 * 超多方块管理器 —— 按 RSC {@code CustomSuperMultiBlockMachine + SuperMultiBlockManager +
 * SuperMultiBlockListener} 的可观察行为原样复原（糖然的四台超多方块机器均无 JS 脚本，
 * 走的全是 RSC 内建逻辑，因此无需脚本钩子）。
 *
 * <p>本类补齐旧实现缺失的五块能力：</p>
 * <ol>
 *   <li><b>方向感知</b>：放置核心时记录玩家朝向（RSC {@code HorizonDirection}），结构按
 *       4 个水平方向旋转匹配——旧实现只有固定朝向，转个方向结构就永远不成形；</li>
 *   <li><b>实例生命周期</b>：{@code coreStorage / monitoring / firstTicks} 三张表 +
 *       重叠检测（结构覆盖另一台的结构时拒绝搭建并广播提示）；</li>
 *   <li><b>dirty 驱动的逐格检测</b>：方块增删/爆炸/活塞/物理等事件把格子标记为脏，
 *       只重检该格（旧实现每 tick 全结构扫描，浑天仪约六百格 × 每刻 × 每台，开销不可接受；
 *       另每 500 tick 全量自检一次对齐 RSC 的自愈）；</li>
 *   <li><b>成形/破坏广播</b>（{@code defaultNotice}）：搭建完成 / 被破坏 / 阻碍搭建，
 *       对 10 格内玩家广播，文案沿用 RSC 原文；</li>
 *   <li><b>投影层</b>（{@code displayProjectiles + allowSwitchDisplayLayer}）：未成形时为每个
 *       结构格生成 BLOCK_DISPLAY 投影（缺失格发光），核心右键切层（潜行=向下），成形后移除。
 *       显示层下标经 {@code StorageCacheUtils} 持久化，重启不丢；重启后按 PDC 收养旧投影。</li>
 * </ol>
 *
 * <p>交互语义（对齐 RSC {@code CustomSuperMultiBlockMachine.onInteract}）：
 * 右键部件/核心 → 成形时打开核心菜单（{@code openMenuWhenClickedParts}）；
 * 未成形时菜单被挡（{@code noMenuWhenNotFormed}），核心右键改为切换投影层；
 * 潜行 + 手持方块放行，让玩家能贴着结构放置。</p>
 */
public final class SuperBlocks implements Listener {

    private SuperBlocks() {}

    // ==================================================================
    // 方向（对齐 RSC HorizonDirection + SuperMultiBlockDefinition.getRotatedMap）
    // ==================================================================

    public enum Dir {
        NORTH, EAST, SOUTH, WEST;

        /** yml 基准朝向（NORTH）下的偏移旋到本朝向：EAST(-z,y,x) / SOUTH(-x,y,-z) / WEST(z,y,-x)。 */
        public int rx(int x, int y, int z) {
            return switch (this) {
                case NORTH -> x;
                case EAST -> -z;
                case SOUTH -> -x;
                case WEST -> z;
            };
        }

        public int rz(int x, int y, int z) {
            return switch (this) {
                case NORTH -> z;
                case EAST -> x;
                case SOUTH -> -z;
                case WEST -> -x;
            };
        }

        /**
         * 玩家 yaw → 结构朝向。
         *
         * <p><b>Minecraft 的 yaw 约定</b>（和数学角度完全不同，之前这里搞反了 180°）：
         * <ul>
         *   <li>{@code yaw = 0}　→ 面向 <b>南</b> {@code (+Z)}</li>
         *   <li>{@code yaw = 90} → 面向 <b>西</b> {@code (-X)}</li>
         *   <li>{@code yaw = 180}→ 面向 <b>北</b> {@code (-Z)}</li>
         *   <li>{@code yaw = 270}→ 面向 <b>东</b> {@code (+X)}</li>
         * </ul>
         * 也就是说 yaw 递增 = 视角顺时针转。</p>
         *
         * <p>旧实现按「0°=北、90°=东」来分档，导致玩家朝南放核心却记成 NORTH，
         * 投影和结构判定整体反向 —— 与 superblock 同源，一并修正。</p>
         */
        public static Dir fromYaw(float yaw) {
            float n = yaw % 360;
            if (n < 0) n += 360;
            if (n >= 315 || n < 45) return SOUTH;     // 面向 +Z
            if (n >= 45 && n < 135) return WEST;      // 面向 -X
            if (n >= 135 && n < 225) return NORTH;    // 面向 -Z
            return EAST;                              // 面向 +X
        }
    }

    /** 结构格相对核心的偏移（不可变，作 Map 键）。 */
    public record Off(int x, int y, int z) {}

    // ==================================================================
    // 实例
    // ==================================================================

    /**
     * 投影引擎的结构提供者：老 4 台配方机器（{@link TTSuperMultiBlockMachine}）与
     * 开凿者复合结构（{@code SuperMbCore}）各自的适配器。
     *
     * <p>两套多方块原本各有一份投影实现（{@code SuperBlocks} / {@code SmbPreview}），
     * 合并后引擎只认本接口——实现方负责把自己的结构展开成「世界坐标 → 格」清单
     * （含卫星等附属结构），渲染、逐格检测、层切换、发光、收养与清扫全部走引擎统一管线。</p>
     */
    public interface StructureHandle {

        /** 机器 id（{@code sweepDeadCores} 判核心归属用）。 */
        String id();

        /** 展示名（成形 / 破坏广播用）。 */
        String displayName();

        /** 核心方块的材质（{@code sweepDeadCores} 的「核心被换成别的方块」判定）。 */
        Material coreMaterial();

        /** 行为开关。开凿者给等效默认（不拦截右键、不广播，投影与提示照常）。 */
        TTSuperMultiBlockMachine.SuperFlags flags();

        /** 主结构模型（残缺提示与诊断日志用；无结构段返回 {@code null}）。 */
        SuperStructure model();

        /**
         * 展开全部结构格（世界坐标，含渲染数据）。
         *
         * <p>约定：<b>主体核心格不含</b>（玩家脚下已在位）；附属结构（如开凿者的卫星）
         * 的<b>核心格要含</b>——它还没放的时候玩家必须能看到该摆哪儿。
         * {@code ok()} 快照仅作参考，逐格判定以 {@code matchesBlock} 现算为准。</p>
         */
        java.util.List<SuperStructure.Cell> cells(Location core, SuperBlocks.Dir dir);

        /**
         * 右键是否完全由本机器自己的处理器独占（{@link #onInteract} 不接管、<b>不 cancel</b>）。
         *
         * <p><b>为什么必须有这个开关</b>：Slimefun 的机器右键走 {@code BlockUseHandler}，
         * 它挂在 {@code PlayerInteractEvent} 之后。{@code onInteract} 一旦
         * {@code setCancelled(true)}，Slimefun 就不再派发 BlockUseHandler——机器自己的
         * 切层 / 开关投影 / 开界面全部失效，玩家看到的只有 {@code onInteract} 顺手开的那个菜单。</p>
         *
         * <p>开凿者三台（主体 + 两个卫星）右键逻辑都在脚本层
         * （{@code KaiZaoZheScript.onUse} → {@code SuperBlocks.cycleLayerOf}），
         * 因此返回 {@code true}。</p>
         */
        default boolean ownsRightClick() { return false; }
    }

    static final class Inst {
        final StructureHandle handle;
        final Location core;
        final Dir dir;
        /** 世界坐标 → 格（含渲染数据与核心标记；主核心格不在其中）。 */
        final Map<Location, SuperStructure.Cell> cells;
        final Set<Location> cellLocs;
        /** 各显示层的绝对 Y（升序）。 */
        final int[] layerYs;
        final Set<Location> correct = new CopyOnWriteArraySet<>();
        volatile boolean formed;
        /** 当前显示层下标；{@link #DISPLAY_ALL} 表示全部层可见。 */
        volatile int layerIndex;
        /** 每格的投影实体组（BlockDisplay + 悬浮文字 TextDisplay）。 */
        final Map<Location, List<Entity>> projectiles = new ConcurrentHashMap<>();
        int tickCount;
        int rescanCount;

        Inst(StructureHandle handle, Location core, Dir dir, java.util.List<SuperStructure.Cell> cellList) {
            this.handle = handle;
            this.core = core;
            this.dir = dir;
            Map<Location, SuperStructure.Cell> map = new java.util.LinkedHashMap<>();
            Set<Location> locs = new CopyOnWriteArraySet<>();
            Set<Integer> ys = new java.util.TreeSet<>();
            World w = core.getWorld();
            for (SuperStructure.Cell c : cellList) {
                if (c == null || c.location() == null) continue;
                Location l = c.location();
                map.put(l, c);
                locs.add(l);
                ys.add(l.getBlockY());
            }
            this.cells = map;
            this.cellLocs = locs;
            int[] arr = new int[ys.size()];
            int i = 0;
            for (int y : ys) arr[i++] = y;
            this.layerYs = arr;
        }

        boolean isFormedNow() {
            return correct.size() >= cellLocs.size() && correct.containsAll(cellLocs);
        }

        boolean isLayerFormed(int y) {
            for (Location l : cellLocs) {
                if (l.getBlockY() != y) continue;
                if (!correct.contains(l)) return false;
            }
            return true;
        }
    }

    // ==================================================================
    // 全局状态（对齐 RSC coreStorage / monitoringLocations / firstTicks / dirtyLocations）
    // ==================================================================

    private static final Map<Location, Inst> CORE = new ConcurrentHashMap<>();
    private static final Map<Location, Inst> MONITOR = new ConcurrentHashMap<>();
    private static final Set<Location> FIRST_TICKS = ConcurrentHashMap.newKeySet();
    private static final ConcurrentLinkedQueue<Dirty> DIRTY = new ConcurrentLinkedQueue<>();

    private record Dirty(Location loc, boolean autoSwitchLayer) {}

    /** 「全部层可见」（对齐 RSC DISPLAY_ALL = -999）。 */
    private static final int DISPLAY_ALL = -999;
    private static NamespacedKey DISPLAY_KEY;
    private static volatile boolean registered;

    // ==================================================================
    // 注册与入口
    // ==================================================================

    /** 注册监听与脏队列消费（幂等；由 loader 在机器注册完后调用）。 */
    public static synchronized void registerOnce() {
        if (registered) return;
        registered = true;
        DISPLAY_KEY = new NamespacedKey(TT.plugin, "superblock_display");
        Bukkit.getPluginManager().registerEvents(new SuperBlocks(), TT.plugin);
        // 脏队列逐刻清空（RSC 用异步任务，我们同步处理——单格检查开销极小，同步更简单安全）
        Bukkit.getScheduler().runTaskTimer(TT.plugin, SuperBlocks::drainDirty, 1L, 1L);
        // 升级前的投影实体是 persistent=true 的，会随区块写进世界存档 —— 启动后清一次。
        // 只删「仍然 persistent 且带本插件标记」的：本轮新建的投影已 setPersistent(false)，
        // 不会被误删（20 tick 后很可能已有机器建档并生成了新投影）。
        Bukkit.getScheduler().runTaskLater(TT.plugin, SuperBlocks::sweepLegacyDisplays, 20L);
    }

    /** 清掉上一版写进存档的持久化投影实体；返回清理数量。 */
    private static void sweepLegacyDisplays() {
        int n = 0;
        for (World w : Bukkit.getWorlds()) {
            try {
                for (Display d : w.getEntitiesByClass(Display.class)) {
                    if (!d.isPersistent()) continue;   // 本轮新建的一律跳过
                    if (!d.getPersistentDataContainer().has(DISPLAY_KEY, PersistentDataType.BOOLEAN)) continue;
                    clearGlowTeam(d);
                    if (d.isValid()) d.remove();
                    n++;
                }
            } catch (Throwable t) {
                TT.log("[超多方块] 启动清理历史投影失败: " + t);
            }
        }
        if (n > 0) TT.log("[超多方块] 启动清理历史投影实体 " + n + " 个（旧版 persistent 残留）");
    }

    /**
     * 插件停用：清掉全部投影实体（含缺块提示）并清空内存索引。
     *
     * <p>由 {@code TangranTechPlugin.onDisable()} 在主线程调用。投影已 setPersistent(false)，
     * 正常关服本就会被回收，这里仍显式清一遍，覆盖 /reload 与插件管理器热卸载
     * （服务器没重启、实体还活着的场景）。</p>
     */
    public static void shutdown() {
        for (Inst inst : new java.util.ArrayList<>(CORE.values())) {
            for (List<Entity> group : inst.projectiles.values()) {
                for (Entity d : group) {
                    clearGlowTeam(d);
                    if (d != null && d.isValid()) d.remove();
                }
            }
            inst.projectiles.clear();
        }
        CORE.clear();
        MONITOR.clear();
        FIRST_TICKS.clear();
        DIRTY.clear();
    }

    /** 核心被放置：记录玩家朝向（持久化，重启不丢）。 */
    public static void onCorePlaced(Location core, Dir dir) {
        try {
            StorageCacheUtils.setData(core, "TTHorizonDirection", dir.name());
        } catch (Throwable ignored) {
            // 存储不可用时退化为默认朝向
        }
    }

    /** 机器 tick 入口：首刻建档 + 周期自愈（对齐 RSC tick 的自愈逻辑并加强）。 */
    public static void onMachineTick(StructureHandle handle, Block core) {
        Location loc = core.getLocation();
        Inst inst = CORE.get(loc);
        if (inst == null) {
            // 对齐 RSC：firstTicks 成功添加才尝试启动；启动失败（结构重叠）不再自动重试，
            // 拆掉重放才会重来（destroy 会从 FIRST_TICKS 移除）
            if (FIRST_TICKS.add(loc)) tryStart(handle, loc);
            return;
        }
        inst.tickCount++;
        if (!inst.formed) {
            // 未成形：每 40 tick 全量重扫自愈，但仅限附近有玩家时——全世界未成形的机器
            // 都自检会造成无意义的扫描开销（性能问题：所有核心都在周期重扫）。
            // 逐格 dirty 检测只覆盖「建档后发生的方块事件」，建档前就摆好的方块
            // （先搭外壳、最后放核心的常见流程）只能靠建档时的初始扫描——
            // 那次扫描一旦读到陈旧/异常数据，这些格子永远不会被事件重检，机器将永远「未成形」。
            if (inst.tickCount % 40 == 0 && playerNearby(loc, 48)) fullRescan(inst);
        } else if (inst.tickCount % 500 == 0 && playerNearby(loc, 48)) {
            for (Location l : inst.cellLocs) DIRTY.add(new Dirty(l, false));
        }
    }

    /** 附近是否有玩家（纯坐标运算，机器 tick 在异步线程也可安全调用）。 */
    private static boolean playerNearby(Location loc, double radius) {
        double r2 = radius * radius;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!p.getWorld().equals(loc.getWorld())) continue;
            double dx = p.getLocation().getX() - loc.getX();
            double dy = p.getLocation().getY() - loc.getY();
            double dz = p.getLocation().getZ() - loc.getZ();
            if (dx * dx + dy * dy + dz * dz <= r2) return true;
        }
        return false;
    }

    /** 缓存的成形状态：管理器无实例时视为未成形（生产暂停，直到首刻建档完成）。 */
    public static boolean isFormed(Location core) {
        Inst inst = CORE.get(core);
        return inst != null && inst.formed;
    }

    /** 该位置是否已存在投影实例（复合结构判断卫星独立实例是否需要让位）。 */
    public static boolean hasInstance(Location core) {
        return CORE.containsKey(core);
    }

    /** 核心被破坏（机器的 BlockBreakHandler 调用）：销毁实例与投影。 */
    public static void destroyAt(Location core) {
        Inst inst = CORE.remove(core);
        if (inst != null) destroy(inst);
    }

    // ==================================================================
    // 生命周期
    // ==================================================================

    private static void tryStart(StructureHandle handle, Location core) {
        // 朝向读取统一收口到 SuperStructure.dirOf（机器类的 isFormed/scanCells 也读它，口径一致）
        Dir dir = SuperStructure.dirOf(core);

        Inst inst = buildInst(handle, core, dir);
        if (inst == null) return;

        // 注册 + 初始扫描必须在主线程：机器 tick 在异步线程触发本方法，异步读方块
        // 有陈旧/异常风险（见 runSync 注释），而初始扫描是「建档前摆好的方块」的唯一判定。
        runSync(() -> {
            if (CORE.containsKey(core)) return;   // 已被同刻的其他路径建档

            // 重叠检测：任一结构格已被别的实例占用 → 拒绝（对齐 RSC startSuperMultiBlock）
            for (Location l : inst.cellLocs) {
                if (MONITOR.containsKey(l)) {
                    if (handle.flags().defaultNotice()) {
                        notice(core, p -> p.sendMessage("§c附近存在其他多方块阻碍，无法搭建该多方块，请拆除后重试。"));
                    }
                    return;
                }
            }

            for (Location l : inst.cellLocs) MONITOR.put(l, inst);
            CORE.put(core, inst);

            // 建档即逐格缓存（对齐 RSC generateCache）
            for (Location l : inst.cellLocs) {
                if (cellMatches(inst, l)) inst.correct.add(l);
            }
            inst.formed = inst.isFormedNow();

            if (inst.formed) {
                noticeFormed(inst);
            } else {
                if (handle.flags().defaultNotice()) {
                    String click = handle.flags().noMenuWhenNotFormed() ? "右键" : "左键";
                    notice(core, p -> p.sendMessage("§a你已放置 " + handle.displayName()
                            + ". §a" + click + " 或 Shift+" + click + "以切换投影层."));
                }
                if (handle.flags().displayProjectiles() && !manualProjectionOff(core)) {
                    spawnProjectiles(inst);
                } else {
                    removeProjectiles(inst);
                }
            }
        });
    }

    /**
     * 从实现方展开好的结构格清单构建实例。
     *
     * <p>原先这里每次建档都要重新遍历一遍「层 → 行 → 列」字符矩阵并查 mapping，
     * 与 {@code TTSuperMultiBlockMachine.isFormed/scanCells} 各自维护一套坐标公式；
     * 现在统一消费 {@link StructureHandle#cells}（老机器=主结构，开凿者=主结构+卫星）。</p>
     */
    private static Inst buildInst(StructureHandle handle, Location core, Dir dir) {
        SuperStructure model = handle.model();
        if (model == null || model.isEmpty()) return null;
        java.util.List<SuperStructure.Cell> cells = handle.cells(core, dir);
        if (cells == null || cells.isEmpty()) return null;
        return new Inst(handle, core, dir, cells);
    }

    private static void destroy(Inst inst) {
        for (Location l : inst.cellLocs) {
            if (MONITOR.get(l) == inst) MONITOR.remove(l);
        }
        CORE.remove(inst.core);
        FIRST_TICKS.remove(inst.core);
        removeProjectiles(inst);
    }

    // ==================================================================
    // 逐格检测（对齐 RSC processDirty）
    // ==================================================================

    private static int sweepTicks;

    private static void drainDirty() {
        // 每 30 秒兜底扫一遍「核心是否还在」：爆炸 / 活塞 / 其它插件移除核心时不会走
        // Slimefun 的 BlockBreakHandler，CORE/MONITOR 和投影实体会一起泄漏（残留来源之一）。
        if (++sweepTicks >= 600) {
            sweepTicks = 0;
            try { sweepDeadCores(); } catch (Throwable ignored) { }
        }
        Dirty d;
        while ((d = DIRTY.poll()) != null) {
            try {
                processDirty(d);
            } catch (Throwable t) {
                TT.log("[超多方块] 脏格子处理出错: " + t);
            }
        }
    }

    /** 核心已不是本机器方块时收掉实例（含投影、缺块提示与 MONITOR 索引）。 */
    private static void sweepDeadCores() {
        if (CORE.isEmpty()) return;
        for (Inst inst : new java.util.ArrayList<>(CORE.values())) {
            Location core = inst.core;
            World w = core.getWorld();
            if (w == null) continue;
            // 区块未加载时 BlockStorage 可能读不到，暂不判定，等加载后再说
            if (!w.isChunkLoaded(core.getBlockX() >> 4, core.getBlockZ() >> 4)) continue;
            String id = com.tangran.tangrantech.native_scripts.SlimefunBridge.blockId(core.getBlock());
            // id 读不到时不能直接判定「核心没了」——BlockStorage 缓存未命中也会返回 null。
            // 只有「明确是别的方块」或「id 为空且方块材质也换了」才销毁，避免每 30 秒误重建。
            boolean replaced = id != null && !id.equalsIgnoreCase(inst.handle.id());
            boolean gone = id == null && core.getBlock().getType() != inst.handle.coreMaterial();
            if (replaced || gone) destroy(inst);
        }
    }

    private static void processDirty(Dirty d) {
        Location loc = d.loc();
        Inst inst = MONITOR.get(loc);
        if (inst == null) return;

        boolean before = inst.formed;
        boolean ok = cellMatches(inst, loc);
        if (ok) {
            inst.correct.add(loc);
        } else {
            inst.correct.remove(loc);
        }
        // 投影随放对/放错即时变化：放对撤掉投影，放错红色发光，仍空着保持白色发光
        refreshCellSync(inst, loc);

        boolean now = inst.isFormedNow();

        // 逐层搭建的自动换层（对齐 RSC autoSwitchLayer：当前层搭完 → 自动切到下一个未成形层）
        if (!now && d.autoSwitchLayer() && inst.layerIndex != DISPLAY_ALL
                && inst.layerIndex >= 0 && inst.layerIndex < inst.layerYs.length) {
            int layerY = inst.layerYs[inst.layerIndex];
            if (inst.isLayerFormed(layerY) && switchToUnformedLayer(inst)
                    && inst.handle.flags().defaultNotice()) {
                notice(loc, p -> p.sendMessage("§c已搭建完成 y=" + layerY));
            }
        }

        if (before && !now) {
            // 结构被破坏：广播 + 销毁实例；下一刻 firstTick 会重新建档（投影重现、缺失格发光）
            inst.formed = false;
            if (inst.handle.flags().defaultNotice()) {
                notice(loc, p -> p.sendMessage("§c" + inst.handle.displayName() + "§c已被破坏!"));
            }
            destroy(inst);
        } else if (!before && now) {
            inst.formed = true;
            noticeFormed(inst);
            if (inst.handle.flags().displayProjectiles()) removeProjectiles(inst);
        }
    }

    /** 切到第一个未成形层；成功返回 true（对齐 RSC switchToUnformedLayer）。 */
    private static boolean switchToUnformedLayer(Inst inst) {
        for (int i = 0; i < inst.layerYs.length; i++) {
            if (!inst.isLayerFormed(inst.layerYs[i])) {
                setLayer(inst, i);
                return true;
            }
        }
        return false;
    }

    /**
     * 未成形实例的全量重扫自愈（主线程执行）。
     *
     * <p>修正「建档时初始扫描读到陈旧数据、之后又没有事件再触发重检」造成的永久未成形；
     * 逐层投影的发光状态同步刷新。成形/破坏的状态迁移与 {@link #processDirty} 同一套语义。</p>
     */
    private static void fullRescan(Inst inst) {
        runSync(() -> {
            if (CORE.get(inst.core) != inst) return;   // 实例已被重建/销毁
            for (Location l : inst.cellLocs) {
                boolean ok = cellMatches(inst, l);
                if (ok) inst.correct.add(l);
                else inst.correct.remove(l);
                // 自愈时同步刷新投影（放对的撤掉、放错的转红、缺失的保持白色发光）
                refreshCellSync(inst, l);
            }
            boolean now = inst.isFormedNow();
            boolean before = inst.formed;
            if (now == before) {
                if (!now && ++inst.rescanCount % 5 == 0) {
                    // 口木同款 checkStructure：给出第一处缺失的具体坐标与期望物品，
                    // 比只报「N/M 格就位」更利于排查（低频：约每 200 tick 一次）
                    String first = "无";
                    try {
                        SuperStructure.StructureCheck chk = inst.handle.model()
                                .checkStructure(inst.core, inst.dir);
                        if (!chk.errors().isEmpty()) first = chk.errors().get(0);
                    } catch (Throwable ignored) {
                        // 诊断信息拿不到不影响主流程
                    }
                    // 周期性状态播报（约每 200 tick 一次）：走 debug，默认静默。
                    // 一台没搭完的机器就能持续刷控制台，平时没必要看；
                    // 排查结构问题时 -Dtangrantech.debug=true 打开。
                    TT.debug("[超多方块] " + inst.handle.id() + " @"
                            + inst.core.getBlockX() + "," + inst.core.getBlockY() + "," + inst.core.getBlockZ()
                            + " 仍未成形: " + inst.correct.size() + "/" + inst.cellLocs.size()
                            + " 格就位（发光方块为缺失格）; 首处缺失: " + first);
                }
                return;
            }
            inst.formed = now;
            if (now) {
                noticeFormed(inst);
                if (inst.handle.flags().displayProjectiles()) removeProjectiles(inst);
            } else {
                if (inst.handle.flags().defaultNotice()) {
                    notice(inst.core, p -> p.sendMessage("§c" + inst.handle.displayName() + "§c已被破坏!"));
                }
                destroy(inst);
            }
        });
    }

    /** 单格比对：与 {@link TTSuperMultiBlockMachine} 的匹配规则一致（粘液按 id、原版按材质）。 */
    private static boolean cellMatches(Inst inst, Location loc) {
        SuperStructure.Cell cell = inst.cells.get(loc);
        if (cell == null) return false;
        return TTSuperMultiBlockMachine.matchesBlock(loc.getBlock(),
                new TTSuperMultiBlockMachine.Expect(cell.wantMaterial(), cell.expectSfId()));
    }

    // ==================================================================
    // 交互（对齐 RSC CustomSuperMultiBlockMachine.onInteract + SuperMultiBlockListener）
    // ==================================================================

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        // 右键方块时本事件对手/副手各发一次——不过滤会连续切两层（实测：一次点击跳两层）
        if (e.getHand() != org.bukkit.inventory.EquipmentSlot.HAND) return;
        Block b = e.getClickedBlock();
        if (b == null) return;
        if (!(e.getPlayer() instanceof Player p)) return;

        Inst inst = MONITOR.get(b.getLocation());
        boolean clickedCore = false;
        if (inst == null) {
            inst = CORE.get(b.getLocation());
            clickedCore = inst != null;
        }
        if (inst == null) return;

        // ── Shift+右键（核心）：循环切换投影朝向 → 关闭 → 再循环 ──
        // 放在 ownsRightClick 之前：朝向和投影是引擎的能力，不该由各机器脚本各写一遍。
        // 5 态循环：N → E → S → W → 关闭 → 回到 N
        if (p.isSneaking() && clickedCore) {
            e.setCancelled(true);
            cycleProjectionState(b.getLocation(), p);
            return;
        }

        // 右键归机器自己管的（开凿者三台）：一律不碰事件。
        // 这里 cancel 会掐断 Slimefun 的 BlockUseHandler，机器脚本就再也收不到 onUse，
        // 表现为「右键只弹容器界面、切不了投影层」。投影 / 判定 / 自愈不受影响，照常走。
        if (inst.handle.ownsRightClick()) return;

        try {
            if (!Slimefun.getProtectionManager().hasPermission(p, b, Interaction.INTERACT_BLOCK)) return;
        } catch (Throwable ignored) {
            // 保护插件缺失时放行
        }

        var tp = p.getInventory().getItemInMainHand().getType();
        boolean holdingBlock = tp.isBlock() && !tp.isAir();
        if (holdingBlock && p.isSneaking()) return;   // 玩家要放方块，放行

        TTSuperMultiBlockMachine.SuperFlags flags = inst.handle.flags();
        boolean formed = inst.formed;

        // 未成形 + 点核心 + 允许换层：右键（noMenuWhenNotFormed 时）切换投影层；潜行=向下
        if (flags.allowSwitchDisplayLayer() && !formed && clickedCore) {
            boolean right = e.getAction().isRightClick();
            if (!holdingBlock && ((flags.noMenuWhenNotFormed() && right)
                    || (!flags.noMenuWhenNotFormed() && !right))) {
                e.setCancelled(true);
                switchLayer(inst, p, p.isSneaking());
                return;
            }
        }

        if (!flags.openMenuWhenClickedParts() && !clickedCore) return;

        // 未成形挡菜单：RSC 用反射替换 BlockMenu.open 实现，这里直接取消事件（行为等价：点了没反应）
        if (flags.noMenuWhenNotFormed() && !formed) {
            if (clickedCore) e.setCancelled(true);
            return;
        }

        // 成形：打开核心菜单（部件点击也开核心菜单）
        e.setCancelled(true);
        BlockMenu menu = StorageCacheUtils.getMenu(inst.core);
        if (menu != null) menu.open(p);
    }

    /** 切换投影层（对齐 RSC switchLayer：单层 ↔ 全部层循环，潜行=向下）。 */
    private static void switchLayer(Inst inst, Player p, boolean down) {
        if (inst.layerYs.length <= 1) return;
        int cur = inst.layerIndex;
        if (cur == DISPLAY_ALL) {
            setLayer(inst, down ? inst.layerYs.length - 1 : 0);
            int idx = inst.layerIndex;
            notice(inst.core, pl -> pl.sendMessage("§a已切换多方块显示层为 y=" + inst.layerYs[idx]
                    + " (第" + (idx + 1) + "/" + inst.layerYs.length + "层)"));
        } else if ((cur == inst.layerYs.length - 1 && !down) || (cur == 0 && down)) {
            setLayer(inst, DISPLAY_ALL);
            notice(inst.core, pl -> pl.sendMessage("§a已切换多方块显示层为所有层"));
        } else {
            setLayer(inst, cur + (down ? -1 : 1));
            int idx = inst.layerIndex;
            notice(inst.core, pl -> pl.sendMessage("§a已切换多方块显示层为 y=" + inst.layerYs[idx]
                    + " (第" + (idx + 1) + "/" + inst.layerYs.length + "层)"));
        }
        try {
            StorageCacheUtils.setData(inst.core, "TTLayerIndex", String.valueOf(inst.layerIndex));
        } catch (Throwable ignored) {
        }
    }

    private static void setLayer(Inst inst, int index) {
        inst.layerIndex = index;
        if (!inst.handle.flags().displayProjectiles()) return;
        for (Map.Entry<Location, List<Entity>> en : inst.projectiles.entrySet()) {
            boolean visible = index == DISPLAY_ALL
                    || (index >= 0 && index < inst.layerYs.length
                        && en.getKey().getBlockY() == inst.layerYs[index]);
            for (Entity e : en.getValue()) {
                if (!(e instanceof Display d) || !d.isValid()) continue;
                d.setTransformation(visible ? visibleTransformation(d) : invisibleTransformation());
            }
        }
    }

    // ==================================================================
    // 投影（对齐 RSC addProjectiles / removeProjectiles / checkProjectiles；
    // 渲染风格统一为原 SmbPreview 同款：精确 BlockData + 每格悬浮文字 + 增量更新）
    // ==================================================================

    /** 方块投影：原点内缩 0.01、缩放 0.98 —— BlockDisplay 原点就在实体坐标上，不能再 +0.5。 */
    private static final Transformation BLOCK_TRANSFORMATION = new Transformation(
            new Vector3f(0.01f, 0.01f, 0.01f), new Quaternionf(),
            new Vector3f(0.98f, 0.98f, 0.98f), new Quaternionf());

    /** 悬浮文字：无变换（位置在生成时已抬高到方块上方）。 */
    private static final Transformation TEXT_TRANSFORMATION = new Transformation(
            new Vector3f(0, 0, 0), new Quaternionf(),
            new Vector3f(1, 1, 1), new Quaternionf());

    private static Transformation invisibleTransformation() {
        return new Transformation(new Vector3f(0, 0, 0), new Quaternionf(),
                new Vector3f(0, 0, 0), new Quaternionf());
    }

    private static Transformation visibleTransformation(Entity d) {
        return (d instanceof BlockDisplay) ? BLOCK_TRANSFORMATION : TEXT_TRANSFORMATION;
    }

    private static void spawnProjectiles(Inst inst) {
        // 生成/收养实体必须主线程（机器 tick 在异步线程触发本方法）
        runSync(() -> spawnProjectilesSync(inst));
    }

    private static void spawnProjectilesSync(Inst inst) {
        World w = inst.core.getWorld();
        for (Location l : inst.cellLocs) {
            SuperStructure.Cell cell = inst.cells.get(l);
            if (cell == null) continue;

            // 档案建立时已经摆好的格子不需要投影（对齐「放对了投影就消失」）
            if (inst.correct.contains(l)) continue;

            // 重启后世界里的旧投影还活着——按 PDC 收养，避免重复生成（对齐 RSC addProjectile 收养分支）
            List<Entity> existing = findAdoptable(w, l);
            List<Entity> group = (existing != null) ? existing : createCellDisplays(w, l, cell);
            if (group == null || group.isEmpty()) continue;
            inst.projectiles.put(l, group);
            for (Entity d : group) {
                applyLayerVisibility(inst, l, d);
                applyGlow(d, l);
            }
        }
        // 初始只显示核心所在层（对齐 RSC addProjectiles 末尾；逐层搭建 + autoSwitchLayer 依赖它）
        int coreIdx = 0;
        for (int i = 0; i < inst.layerYs.length; i++) {
            if (inst.layerYs[i] == inst.core.getBlockY()) { coreIdx = i; break; }
        }
        setLayer(inst, coreIdx);
        try {
            StorageCacheUtils.setData(inst.core, "TTLayerIndex", String.valueOf(coreIdx));
        } catch (Throwable ignored) {
        }
    }

    /** 按格创建投影实体组：精确 BlockData 的半透明方块 + 「该放什么」悬浮文字。 */
    private static List<Entity> createCellDisplays(World w, Location l, SuperStructure.Cell cell) {
        List<Entity> out = new ArrayList<>(2);
        Material mat = cell.wantMaterial();
        if (mat == null || !mat.isBlock()) return out;

        // 投影用「期望方块的完整状态」渲染：上半砖 / 下半砖、楼梯朝向、漏斗方向一眼可见
        org.bukkit.block.data.BlockData data;
        try {
            String want = cell.wantBlockData();
            data = (want != null && !want.isBlank())
                    ? Bukkit.createBlockData(want) : mat.createBlockData();
        } catch (Throwable t) {
            data = mat.createBlockData();
        }
        org.bukkit.block.data.BlockData finalData = data;

        try {
            BlockDisplay d = w.spawn(l.clone(), BlockDisplay.class, e -> {
                e.setBlock(finalData);
                e.setViewRange(0.6f);
            });
            applyCommonDisplayFlags(d);
            d.setTransformation(BLOCK_TRANSFORMATION);
            out.add(d);
        } catch (Throwable t) {
            TT.log("[超多方块] 投影方块生成失败 " + l + ": " + t);
            return out;
        }

        // 悬浮文字：该格该放什么方块（粘液物品名 / 中文材质名），省得玩家去翻 yml。
        // 文字失败不影响方块投影。
        try {
            TextDisplay txt = w.spawn(l.clone().add(0.5, 1.35, 0.5), TextDisplay.class, e -> {
                e.setBillboard(Display.Billboard.CENTER);
                e.setShadowed(true);
                e.setSeeThrough(false);
                e.setViewRange(0.5f);
                e.setAlignment(TextDisplay.TextAlignment.CENTER);
            });
            applyCommonDisplayFlags(txt);
            txt.setTransformation(TEXT_TRANSFORMATION);
            txt.text(net.kyori.adventure.text.Component.text(
                    org.bukkit.ChatColor.translateAlternateColorCodes('&', "§e" + blockName(cell))));
            out.add(txt);
        } catch (Throwable ignored) {
            // 文字实体生成失败只丢提示，不影响指引
        }
        return out;
    }

    /** 该格该放什么方块（中文名优先）。 */
    private static String blockName(SuperStructure.Cell cell) {
        String id = cell.expectSfId();
        if (id != null && !id.isBlank()) {
            try {
                var sf = io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem
                        .getById(id.toUpperCase(java.util.Locale.ROOT));
                if (sf != null && sf.getItem() != null && sf.getItem().hasItemMeta()
                        && sf.getItem().getItemMeta() != null
                        && sf.getItem().getItemMeta().hasDisplayName()) {
                    return org.bukkit.ChatColor.stripColor(sf.getItem().getItemMeta().getDisplayName());
                }
            } catch (Throwable ignored) {
                // 退到 id
            }
            return id;
        }
        Material m = cell.wantMaterial();
        if (m == null) return "?";
        try {
            String zh = com.tangran.tangrantech.util.ZhNames.of(m);
            if (zh != null && !zh.isBlank()) return zh;
        } catch (Throwable ignored) {
            // 退到材质名
        }
        return m.name();
    }

    /**
     * 口木 {@code StructureProjectionHelper} 同款的统一实体属性。
     *
     * <p><b>{@code setPersistent(false)} 是防「投影实体残留」的关键</b>：Bukkit 的 Display
     * 默认 persistent=true，会随区块写进世界存档；服务器重启后 {@code CORE / MONITOR /
     * inst.projectiles} 三张内存表全空，旧投影没人认领也没人删，就永久留在原地。
     * 关掉持久化后重启由服务端自然回收，{@link #findAdoptable} 只用于插件 reload
     * （服务器没重启、实体还活着）的兜底。</p>
     *
     * <p>视距（viewRange）与变换由各实体生成处按类型单独设置，这里不覆盖。</p>
     */
    private static void applyCommonDisplayFlags(Display d) {
        d.getPersistentDataContainer().set(DISPLAY_KEY, PersistentDataType.BOOLEAN, true);
        d.setPersistent(false);
        d.setBrightness(new Display.Brightness(15, 15));
        d.setGravity(false);
        d.setInvulnerable(true);
        d.setCustomNameVisible(false);
    }

    /** 该格是不是「放了东西但不是要的那个」——放错才会显示红色发光（空气/洞穴空气都算空）。 */
    private static boolean isWrongBlock(Location loc) {
        try {
            return !loc.getBlock().getType().isAir();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 刷新单格投影：放对了 → 投影消失；放错了 → 红色发光；还空着 → 白色发光提示。
     *
     * <p>主线程内联（脏队列由主线程定时任务消费；tick 通道进来时经 {@link #runSync} 调度）。</p>
     */
    private static void refreshCell(Inst inst, Location loc) {
        if (!inst.handle.flags().displayProjectiles()) return;
        if (Bukkit.isPrimaryThread()) refreshCellSync(inst, loc);
        else runSync(() -> refreshCellSync(inst, loc));
    }

    private static void refreshCellSync(Inst inst, Location loc) {
        if (CORE.get(inst.core) != inst) return;          // 实例已被重建/销毁
        if (!inst.handle.flags().displayProjectiles()) return;
        List<Entity> group = inst.projectiles.get(loc);

        if (inst.correct.contains(loc)) {
            // 放对了：撤掉该格投影
            if (group != null) {
                removeGroup(group);
                inst.projectiles.remove(loc);
            }
            return;
        }

        SuperStructure.Cell cell = inst.cells.get(loc);
        if (cell == null) return;
        if (group == null || !groupValid(group)) {
            // 先收养世界里已有的同格投影：插件 reload / 实例重建后 projectiles 是空的，
            // 直接重建会叠出第二套实体 —— 这是「投影实体残留」的一个真实来源。
            group = findAdoptable(loc.getWorld(), loc);
            if (group == null || group.isEmpty()) group = createCellDisplays(loc.getWorld(), loc, cell);
            if (group == null || group.isEmpty()) return;
            inst.projectiles.put(loc, group);
            for (Entity d : group) applyLayerVisibility(inst, loc, d);
        }
        for (Entity d : group) applyGlow(d, loc);
    }

    /** 组内至少有一个有效实体即视为整组有效（缺一半也整组重建，避免文字/方块错位）。 */
    private static boolean groupValid(List<Entity> group) {
        for (Entity e : group) {
            if (e == null || !e.isValid()) return false;
        }
        return !group.isEmpty();
    }

    private static void removeGroup(List<Entity> group) {
        for (Entity e : group) {
            clearGlowTeam(e);
            if (e != null && e.isValid()) e.remove();
        }
    }

    /** 按当前显示层决定该格实体组可见与否（越界/全部层可见的语义与 {@link #setLayer} 一致）。 */
    private static void applyLayerVisibility(Inst inst, Location loc, Entity d) {
        if (!(d instanceof Display disp) || !disp.isValid()) return;
        int index = inst.layerIndex;
        boolean visible = index == DISPLAY_ALL
                || (index >= 0 && index < inst.layerYs.length && loc.getBlockY() == inst.layerYs[index]);
        disp.setTransformation(visible ? visibleTransformation(d) : invisibleTransformation());
    }

    /**
     * 设置投影发光：缺失格白色发光、放错格<b>红色</b>发光。
     *
     * <p>只对方块投影生效——悬浮文字发光会盖住内容，不参与。
     * MC 的发光颜色由记分板队伍颜色决定，所以「红色」必须靠队伍：把实体加进一个
     * {@link org.bukkit.ChatColor#RED} 的队伍即可；移出队伍即回到默认白色。</p>
     */
    private static void applyGlow(Entity d, Location loc) {
        if (!(d instanceof Display disp) || !disp.isValid()) return;
        disp.setGlowing(true);
        try {
            Team team = wrongTeam();
            String entry = disp.getUniqueId().toString();
            boolean in = team.hasEntry(entry);
            boolean wrong = isWrongBlock(loc);
            if (wrong && !in) team.addEntry(entry);
            else if (!wrong && in) team.removeEntry(entry);
        } catch (Throwable t) {
            TT.log("[超多方块] 投影发光着色失败: " + t);
        }
    }

    /** 「放错」专用的记分板队伍（红色发光）。 */
    private static Team wrongTeam() {
        Scoreboard board = Bukkit.getScoreboardManager().getMainScoreboard();
        Team team = board.getTeam(WRONG_TEAM);
        if (team == null) {
            team = board.registerNewTeam(WRONG_TEAM);
            team.setColor(org.bukkit.ChatColor.RED);
            team.setCanSeeFriendlyInvisibles(false);
        }
        return team;
    }

    private static final String WRONG_TEAM = "tt_superblock_wrong";

    /** 找同一格上已存在的投影实体组（reload 后收养防叠影；方块与文字一起收）。 */
    /**
     * 收养该格已有的投影实体（插件 reload / 旧版本升级后，世界里的实体还活着；
     * 不收养就会叠出第二套投影 —— 这是「一格两套投影」的来源之一）。
     *
     * <p>锚点分三个互不相交的区：<b>角点</b>（整数坐标，本引擎 BlockDisplay 的生成点）、
     * <b>文字</b>（上方 +1.35，本引擎 TextDisplay 的生成点）、<b>中心</b>（+0.5,+0.5,+0.5，
     * 已删除的缺块提示红标 ItemDisplay 的生成点）。角点/文字区收养同型实体、
     * 清掉异型残留；中心区只清不放（本引擎已不用中心锚点）。
     * 相邻格的锚点实体（如下方格的文字牌落在 +0.35）不在任何区内，绝不误杀。</p>
     */
    private static List<Entity> findAdoptable(World w, Location l) {
        List<Entity> out = null;
        Location corner = l;
        Location center = l.clone().add(0.5, 0.5, 0.5);
        Location text = l.clone().add(0.5, 1.35, 0.5);
        for (Entity e : w.getNearbyEntities(l, 0.8, 1.9, 0.8)) {
            if (!(e instanceof Display d)) continue;
            if (!hasTangranTag(d)) continue;
            Location el = d.getLocation();
            if (el.getWorld() != l.getWorld()) continue;

            boolean atBlock = near(el, corner, 0.15) && d.getType() == EntityType.BLOCK_DISPLAY;
            boolean atText = near(el, text, 0.25) && d.getType() == EntityType.TEXT_DISPLAY;
            if (atBlock || atText) {
                if (out == null) out = new ArrayList<>(2);
                out.add(d);
            } else if (near(el, corner, 0.15) || near(el, text, 0.25) || near(el, center, 0.08)) {
                // 本格锚点上的异型实体（旧缺块提示红标 / 错位文字牌等）：清掉
                clearGlowTeam(d);
                if (!d.isDead() && d.isValid()) d.remove();
            }
            // 其余（相邻格的锚点实体）不归本格管
        }
        return out;
    }

    /** 三轴差值均在 {@code r} 内（盒式近似距离）。 */
    private static boolean near(Location a, Location b, double r) {
        return Math.abs(a.getX() - b.getX()) <= r
                && Math.abs(a.getY() - b.getY()) <= r
                && Math.abs(a.getZ() - b.getZ()) <= r;
    }

    /** 实体 PDC 里有没有糖然命名空间的标记（本引擎投影 / 旧版提示等都算）。 */
    private static boolean hasTangranTag(Entity e) {
        try {
            for (NamespacedKey k : e.getPersistentDataContainer().getKeys()) {
                if (TT.plugin.getName().equals(k.getNamespace())) return true;
            }
        } catch (Throwable ignored) {
            // PDC 读取失败当无标记
        }
        return false;
    }

    private static void removeProjectiles(Inst inst) {
        // 移除实体必须主线程（tryStart 在异步机器 tick 里也会走到这里）
        runSync(() -> {
            for (List<Entity> group : inst.projectiles.values()) {
                removeGroup(group);
            }
            inst.projectiles.clear();
        });
    }

    /** 把实体从「放错」队伍里摘掉（实体移除后队伍条目不会自动消失，留着会无限累积）。 */
    private static void clearGlowTeam(Entity d) {
        if (d == null) return;
        try {
            Team team = Bukkit.getScoreboardManager().getMainScoreboard().getTeam(WRONG_TEAM);
            if (team != null) team.removeEntry(d.getUniqueId().toString());
        } catch (Throwable ignored) {
            // 记分板不可用时忽略
        }
    }

    // ==================================================================
    // 对外交互 API（开凿者卫星等非 RSC 交互路径使用）
    // ==================================================================

    /**
     * 手动朝向 / 投影状态（核心方块数据 {@code TTManualDir}）。
     *
     * <p>值语义：</p>
     * <ul>
     *   <li>缺失 / 空 —— <b>自动</b>：跟随方块 facing，投影正常显示；</li>
     *   <li>{@code "0"}~{@code "3"} —— 强制 NORTH / EAST / SOUTH / WEST，投影正常显示；</li>
     *   <li>{@code "off"} —— <b>投影关闭</b>（结构与判定照常，只是不生成投影实体）。</li>
     * </ul>
     */
    private static final String DATA_MANUAL_DIR = "TTManualDir";

    /** 手动朝向的四个取值顺序（下标记与 {@code TTManualDir} 的 0~3 一致）。 */
    private static final Dir[] MANUAL_DIRS = {Dir.NORTH, Dir.EAST, Dir.SOUTH, Dir.WEST};

    /** 读原始值（读不到返回空串）。 */
    private static String manualDirRaw(Location core) {
        try {
            String v = StorageCacheUtils.getData(core, DATA_MANUAL_DIR);
            return v == null ? "" : v.trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 投影是否被玩家手动关掉了（{@code TTManualDir == "off"}）。 */
    private static boolean manualProjectionOff(Location core) {
        return "off".equals(manualDirRaw(core));
    }

    /**
     * Shift+右键核心：5 态循环切换投影。
     *
     * <pre>
     *   自动 / 关闭 ──▶ N ──▶ E ──▶ S ──▶ W ──▶ 关闭 ──▶ N ──▶ …
     * </pre>
     *
     * <p>也就是「前四次切换投影方向，第五次关闭投影，然后回到第一个方向」，如此往复。</p>
     *
     * <p><b>为什么要 destroy 重建</b>：{@code Inst.dir} 是 {@code final}，投影实体、
     * 逐格缓存 {@code correct}、层表 {@code layerYs} 全都是按建档时的方向算出来的。
     * 换方向必须整份实例重建，否则会出现「投影按新方向画、判定按旧方向算」的错位。</p>
     *
     * <p>重建路径：{@code destroy()} 会把核心从 {@code FIRST_TICKS} 移除，
     * 下一 tick {@code onMachineTick} 重新 {@code add} 成功 → {@code tryStart} 按新方向建档。</p>
     */
    private static void cycleProjectionState(Location core, Player p) {
        Inst inst = CORE.get(core);
        if (inst == null) return;
        if (inst.formed) {
            // 已成形不再需要投影（成形时本来就会 removeProjectiles），直接提示
            tell(p, "§7结构已成形，投影不再显示。");
            return;
        }

        String cur = manualDirRaw(core);
        int next;
        if (cur.isEmpty() || "off".equals(cur)) {
            next = 0;                                   // 自动 / 关闭 → 第一个方向
        } else {
            int now;
            try {
                now = Integer.parseInt(cur);
            } catch (Throwable t) {
                now = -1;
            }
            next = (now < 0) ? 0 : now + 1;             // 下一个方向；3 → 4 表示「关闭」
        }

        String stored = (next >= MANUAL_DIRS.length) ? "off" : String.valueOf(next);
        try {
            StorageCacheUtils.setData(inst.core, DATA_MANUAL_DIR, stored);
        } catch (Throwable ignored) {
            tell(p, "§c保存朝向失败（方块数据不可写）。");
            return;
        }

        // 方向 / 开关都变了 → 整份重建（Inst.dir 是 final，见方法注释）
        destroy(inst);
        SuperStructure.invalidateDir(core);

        if ("off".equals(stored)) {
            tell(p, "§7投影已关闭。§8（再 Shift+右键重新开启）");
        } else {
            Dir d = MANUAL_DIRS[next];
            tell(p, "§a投影朝向已切换为 §f" + dirCn(d) + "§a（第 " + (next + 1) + "/4 个方向）");
            // 立刻重建，免得等到下一 tick 才出现（Inst 自己就带 handle）
            StructureHandle saved = inst.handle;
            Location coreLoc = inst.core;
            runSync(() -> {
                if (!CORE.containsKey(coreLoc)) tryStart(saved, coreLoc);
            });
        }
    }

    /** 朝向的中文名（提示用）。 */
    private static String dirCn(Dir d) {
        return switch (d) {
            case NORTH -> "北";
            case EAST -> "东";
            case SOUTH -> "南";
            case WEST -> "西";
        };
    }

    /** 单播提示（主线程直接发，异步时排到主线程）。 */
    private static void tell(Player p, String msg) {
        if (p == null) return;
        runSync(() -> {
            if (p.isOnline()) p.sendMessage(msg);
        });
    }

    /** 整机投影开关状态（写在核心方块数据上，重启保留）。 */
    private static boolean projectionOff(Inst inst) {
        try {
            return "1".equals(StorageCacheUtils.getData(inst.core, "TTPreviewOff"));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 整机投影开关（开凿者卫星上的 Shift+右键走这里）。
     *
     * @return {@code true} = 现在是「开」
     */
    public static boolean toggleProjection(Block core) {
        Inst inst = CORE.get(core.getLocation());
        if (inst == null) return false;
        boolean nowOn = projectionOff(inst);
        try {
            StorageCacheUtils.setData(inst.core, "TTPreviewOff", nowOn ? "0" : "1");
        } catch (Throwable ignored) {
        }
        if (nowOn) {
            if (inst.handle.flags().displayProjectiles()) spawnProjectiles(inst);
        } else {
            removeProjectiles(inst);
        }
        return nowOn;
    }

    /**
     * 切换投影层（潜行 = 反向循环）。
     *
     * @return 给玩家的提示；层数 ≤ 1 时返回 {@code null}
     */
    public static String cycleLayerOf(Block core, boolean down) {
        Inst inst = CORE.get(core.getLocation());
        if (inst == null || inst.layerYs.length <= 1) return null;
        int cur = inst.layerIndex;
        if (cur == DISPLAY_ALL) {
            setLayer(inst, down ? inst.layerYs.length - 1 : 0);
        } else if ((cur == inst.layerYs.length - 1 && !down) || (cur == 0 && down)) {
            setLayer(inst, DISPLAY_ALL);
        } else {
            setLayer(inst, cur + (down ? -1 : 1));
        }
        try {
            StorageCacheUtils.setData(inst.core, "TTLayerIndex", String.valueOf(inst.layerIndex));
        } catch (Throwable ignored) {
        }
        return inst.layerIndex == DISPLAY_ALL
                ? "§a已切换显示层为§f所有层"
                : "§a已切换显示层为 §fy=" + inst.layerYs[inst.layerIndex]
                  + " §7(第 " + (inst.layerIndex + 1) + "/" + inst.layerYs.length + " 层)";
    }

    // ==================================================================
    // 世界事件 → 脏标记（事件清单对齐 RSC SuperMultiBlockListener）
    // ==================================================================

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent e) { DIRTY.add(new Dirty(e.getBlock().getLocation(), true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent e) { DIRTY.add(new Dirty(e.getBlock().getLocation(), true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        for (Block b : e.blockList()) DIRTY.add(new Dirty(b.getLocation(), true));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        for (Block b : e.blockList()) DIRTY.add(new Dirty(b.getLocation(), true));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockDamage(BlockDamageEvent e) { DIRTY.add(new Dirty(e.getBlock().getLocation(), true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent e) { DIRTY.add(new Dirty(e.getBlock().getLocation(), true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCauldron(CauldronLevelChangeEvent e) { DIRTY.add(new Dirty(e.getBlock().getLocation(), true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLeavesDecay(LeavesDecayEvent e) { DIRTY.add(new Dirty(e.getBlock().getLocation(), true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTNTPrime(TNTPrimeEvent e) { DIRTY.add(new Dirty(e.getBlock().getLocation(), true)); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        for (Block b : e.getBlocks()) DIRTY.add(new Dirty(b.getLocation(), true));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        for (Block b : e.getBlocks()) DIRTY.add(new Dirty(b.getLocation(), true));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPhysics(BlockPhysicsEvent e) { DIRTY.add(new Dirty(e.getBlock().getLocation(), false)); }

    // ==================================================================
    // 杂项
    // ==================================================================

    private static void noticeFormed(Inst inst) {
        if (!inst.handle.flags().defaultNotice()) return;
        notice(inst.core, p -> p.sendMessage("§a已搭建完成 " + inst.handle.displayName()));
    }

    /**
     * 主线程执行：已在主线程则内联，否则调度到下一刻。
     *
     * <p>必须包住所有实体/玩家操作——Slimefun 的 TickerTask 在<b>异步线程</b>跑机器 tick
     * （实测栈：ForkJoinPool worker 触发 AsyncCatcher「failed main thread check」），
     * getNearbyPlayers / spawnEntity / getNearbyEntities 从异步调用会被拦截且投影生成中断。
     * RSC 原版正是用 {@code Asynchronized.runTask} 包住全部实体操作，此处对齐。</p>
     */
    private static void runSync(Runnable r) {
        if (Bukkit.isPrimaryThread()) {
            r.run();
        } else {
            Bukkit.getScheduler().runTask(TT.plugin, r);
        }
    }

    private static void notice(Location loc, Consumer<Player> msg) {
        runSync(() -> {
            try {
                loc.getWorld().getNearbyPlayers(loc, 10).forEach(msg);
            } catch (Throwable ignored) {
            }
        });
    }
}
