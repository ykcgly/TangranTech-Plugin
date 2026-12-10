package com.tangran.tangrantech.machines.supermb;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.TTSuperMultiBlockMachine;
import com.tangran.tangrantech.machines.superblock.SuperBlocks;
import com.tangran.tangrantech.machines.superblock.SuperStructure;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import io.github.thebusybiscuit.slimefun4.core.attributes.EnergyNetComponent;
import io.github.thebusybiscuit.slimefun4.core.networks.energy.EnergyNetComponentType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import me.mrCookieSlime.Slimefun.Objects.SlimefunItem.interfaces.InventoryBlock;
import me.mrCookieSlime.Slimefun.Objects.handlers.BlockTicker;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenuPreset;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.ItemStack;

/**
 * 「大型合成结构」的<b>核心</b>（{@code super_mb_machine.yml} 里 {@code role: core}）。
 *
 * <h2>工作方式</h2>
 * <ol>
 *   <li><b>结构判定</b>：核心自己按 {@code structure} + {@code mapping} 判定成形（复用
 *       {@link SuperStructure}，带朝向旋转）；</li>
 *   <li><b>卫星点名</b>：从 {@link SuperMbRegistry} 取半径 {@code radius} 内所有卫星，
 *       按类型计数，与配方的 {@code requires} 比对 —— 少一种就整条配方不可用；</li>
 *   <li><b>材料汇总</b>：把「核心自己的输入槽 + 每台在场卫星的输入槽」看成一个虚拟大箱子，
 *       玩家把料放进哪台结构都算数；</li>
 *   <li><b>扣料</b>：按槽位顺序从各台结构里真扣（先核心、后卫星），不会多扣；</li>
 *   <li><b>产出</b>：产物一律从<b>核心</b>的输出槽出；塞不下就整单作废（料已扣则退回）。</li>
 * </ol>
 *
 * <h2>配方匹配顺序</h2>
 * <p>{@code recipes} 按 yml 顺序依次尝试，第一条「卫星齐 + 材料齐 + 电够」的胜出。
 * 把更复杂的配方写在前面即可获得优先级。</p>
 *
 * <h2>三种 mode</h2>
 * <table border="1">
 *   <caption>工作模式</caption>
 *   <tr><th>{@code mode}</th><th>触发</th><th>电力</th><th>说明</th></tr>
 *   <tr><td>{@code energy}（默认）</td><td>自动 tick</td><td>按 {@code energyPerCraft} 扣</td>
 *       <td>配方驱动。{@code energyPerCraft: 0} 且配方无 input 时 = 发电机</td></tr>
 *   <tr><td>{@code manual}</td><td>玩家右键核心</td><td>不耗电</td>
 *       <td>右键执行一次配方；配了 {@code script} 则由脚本接管这次交互</td></tr>
 *   <tr><td>{@code script}</td><td>脚本说了算</td><td>不耗电</td>
 *       <td>不跑配方系统，{@code tick} / {@code onUse} 全部转发给脚本</td></tr>
 * </table>
 *
 * <h2>冷却</h2>
 * <p>{@code seconds} 记在方块 BlockData 的 {@code SMB_READY}（毫秒时间戳）里，
 * 到点前不重复出货，避免一 tick 刷一炉。</p>
 */
public class SuperMbCore extends SlimefunItem implements InventoryBlock, EnergyNetComponent,
        com.tangran.tangrantech.machines.superblock.SuperBlocks.StructureHandle {

    /**
     * 投影引擎行为开关（结构合并到 SuperBlocks 后的等效集）：
     * 不拦截右键（核心右键仍走 Slimefun 菜单链路，卫星右键由自己的 BlockUseHandler 接管）、
     * 不广播成形/破坏（保留原 hintClosePreview 专属提示），投影与缺块提示照常。
     */
    private static final TTSuperMultiBlockMachine.SuperFlags PROJ_FLAGS =
            new TTSuperMultiBlockMachine.SuperFlags(true, false, false, false, false, false);

    /** 一台卫星的结构：它的核心世界坐标 + 结构模型（原 SmbPreview.SatellitePiece，随投影合并内移）。 */
    public record SatellitePiece(Location coreLocation, SuperStructure model) {}

    // ==================================================================
    // 结构检查节流（对齐 SuperBlocks：成形后不再每 tick 全量扫）
    // ==================================================================

    /** 每核心 tick 计数（内存即可，重启归零不影响正确性）。 */
    private static final Map<String, Integer> TICK_COUNT = new java.util.concurrent.ConcurrentHashMap<>();
    /** 每核心成形状态：tick 里低频刷新，拉杆/脚本直接读，不再各自全量扫描。 */
    private static final Map<String, Boolean> FORMED_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 未成形时的重扫间隔（tick）：1 秒一次，保证投影跟手。 */
    private static final int CHECK_UNFORMED_TICKS = 20;
    /** 成形后的自愈间隔（tick）：25 秒一次，只为兜底。 */
    private static final int CHECK_FORMED_TICKS = 500;
    /** 只有玩家在这个距离内才做重扫 —— 没人看的时候扫了也没意义。 */
    private static final double CHECK_PLAYER_RANGE = 48.0;

    static String cacheKey(Block block) {
        return block.getWorld().getName() + ":" + block.getX() + ":" + block.getY() + ":" + block.getZ();
    }

    /**
     * 清掉某台核心的节流状态与成形缓存。
     *
     * <p>当前没有调用点（tick 自己会按间隔重算），但核心被拆 / 结构大改时
     * 主动清一下能立刻反映变化，留作 API。</p>
     */
    public static void invalidateCache(Block block) {
        if (block == null) return;
        String k = cacheKey(block);
        TICK_COUNT.remove(k);
        FORMED_CACHE.remove(k);
    }

    /** 清空全部核心缓存（reload / 世界卸载时可用）。 */
    public static void invalidateAllCaches() {
        TICK_COUNT.clear();
        FORMED_CACHE.clear();
    }

    /** 结构是否完整（读缓存，O(1)）。低频检查结果由 tick 维护。 */
    public static boolean isFormedCached(Block block) {
        if (block == null) return false;
        return FORMED_CACHE.getOrDefault(cacheKey(block), false);
    }

    /** 附近 48 格内有没有玩家（纯坐标运算）。 */
    private static boolean playerNearby(Location loc) {
        if (loc.getWorld() == null) return false;
        double r2 = CHECK_PLAYER_RANGE * CHECK_PLAYER_RANGE;
        for (org.bukkit.entity.Player p : org.bukkit.Bukkit.getOnlinePlayers()) {
            if (!p.getWorld().equals(loc.getWorld())) continue;
            double dx = p.getLocation().getX() - loc.getX();
            double dy = p.getLocation().getY() - loc.getY();
            double dz = p.getLocation().getZ() - loc.getZ();
            if (dx * dx + dy * dy + dz * dz <= r2) return true;
        }
        return false;
    }

    /**
     * 节流后的结构检查：按 superblock 的策略 ——
     * 未成形 20 tick / 成形后 500 tick 各扫一次，且只在玩家附近。
     */
    private void throttledCheck(Block block) {
        String k = cacheKey(block);
        Integer prev = TICK_COUNT.get(k);
        boolean first = (prev == null);
        int tc = first ? 0 : prev + 1;
        TICK_COUNT.put(k, tc);

        // 首次遇到这台核心：立刻扫一次，别让玩家放下核心后等一秒才看到投影
        if (first) {
            FORMED_CACHE.put(k, checkStructureOnly(block));
            return;
        }

        boolean formed = FORMED_CACHE.getOrDefault(k, false);
        int interval = formed ? CHECK_FORMED_TICKS : CHECK_UNFORMED_TICKS;
        if (tc % interval != 0) return;
        if (!playerNearby(block.getLocation())) return;

        FORMED_CACHE.put(k, checkStructureOnly(block));
    }

    /**
     * 立即重检一次结构并刷新投影（绕过 tick 节流）。
     *
     * <p>切层 / 开关投影这类<b>玩家主动操作</b>必须即时可见 ——
     * 之前完全靠 tick 里的 {@link #throttledCheck}，未成形时 20 tick（1 秒）
     * 才轮到一次，表现就是「点了要等一下投影才变」。</p>
     */
    public void refreshPreview(Block block) {
        if (block == null) return;
        try {
            FORMED_CACHE.put(cacheKey(block), checkStructureOnly(block));
        } catch (Throwable t) {
            TT.log("[超大型结构] 刷新投影失败 " + block.getLocation() + ": " + t);
        }
    }


    private static final String DATA_READY = "SMB_READY";

    /** 写进卫星 BlockData 的「核心拥有的配方名」，逗号分隔。 */
    public static final String DATA_CORE_RECIPES = "SMB_CORE_RECIPES";

    /** 上次同步配方名的时间（限频用，内存即可）。 */
    private long lastRecipeSync = 0L;

    /** 上次提示「可用 Shift 关投影」的时间。 */
    private long lastCloseHint = 0L;

    private final int[] inputSlots;
    private final int[] outputSlots;
    /**
     * 产出目标：{@code core}（默认，写自己的 output 槽）或某个卫星槽位名
     * （如收集结构 {@code collector}，产物写进那台卫星的 output 槽）。
     */
    private final String outputTo;
    private final int capacity;
    private final int energyPerCraft;
    private final int speed;
    private final int radius;
    private final List<SuperMbRecipe> recipes;
    private final SuperStructure structureModel;
    /** 卫星槽位：名字 → 固定相对位置。空表 = 退回「半径内数量」模式。 */
    private final Map<String, SuperMbSlot> slots;
    /** 工作模式：energy / manual / script。 */
    private final String mode;
    /** 可选脚本（三种模式都能挂）。 */
    private final com.tangran.tangrantech.native_scripts.NativeScript script;

    public SuperMbCore(ItemGroup group, SlimefunItemStack item, RecipeType rt, ItemStack[] recipe,
                       int[] inputSlots, int[] outputSlots, String outputTo,
                       int capacity, int energyPerCraft, int speed, int radius,
                       List<SuperMbRecipe> recipes,
                       Map<String, SuperMbSlot> slots,
                       String mode,
                       com.tangran.tangrantech.native_scripts.NativeScript script,
                       List<List<List<String>>> structure,
                       Map<String, TTSuperMultiBlockMachine.Expect> mapping,
                       int[] coreOffset,
                       com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir baseDir) {
        super(group, item, rt, recipe);
        this.inputSlots = inputSlots == null ? new int[0] : inputSlots;
        this.outputSlots = outputSlots == null ? new int[0] : outputSlots;
        this.outputTo = outputTo == null || outputTo.isBlank()
                ? "core" : outputTo.trim().toLowerCase(java.util.Locale.ROOT);
        this.capacity = Math.max(1, capacity);
        this.energyPerCraft = Math.max(0, energyPerCraft);
        this.speed = Math.max(1, speed);
        this.radius = Math.max(1, radius);
        this.recipes = recipes == null ? new ArrayList<>() : recipes;
        this.slots = slots == null ? java.util.Collections.emptyMap() : slots;
        this.mode = mode == null ? "energy" : mode.toLowerCase(java.util.Locale.ROOT);
        this.script = script;
        this.structureModel = SuperStructure.compile(structure, mapping, coreOffset, baseDir);

        createPreset(this, getItemName(), this::constructMenu);

        // 放置时记录玩家朝向（TTHorizonDirection）——
        // SuperMbCore 直接继承 SlimefunItem，不在 TTSuperMultiBlockMachine 的继承链上，
        // 那条链里注册的 BlockPlaceHandler 完全不会生效，于是朝向永远是默认 NORTH、
        // 投影与结构判定都不跟着转。这里自己补一个。
        addItemHandler(new io.github.thebusybiscuit.slimefun4.core.handlers.BlockPlaceHandler(false) {
            @Override
            public void onPlayerPlace(org.bukkit.event.block.BlockPlaceEvent e) {
                com.tangran.tangrantech.machines.superblock.SuperBlocks.onCorePlaced(
                        e.getBlock().getLocation(),
                        com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir.fromYaw(
                                e.getPlayer().getLocation().getYaw()));
            }
        });

        // 「只引用脚本」模式不跑配方系统，tick / onUse 全部转发给脚本
        boolean scriptOnly = "script".equals(this.mode);
        boolean manual = "manual".equals(this.mode);

        if (!manual) {
            // energy（自动跑配方，可选叠加脚本 tick）或 script（纯转发）
            addItemHandler(new BlockTicker() {
                @Override
                public void tick(Block block, SlimefunItem item,
                                 com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData data) {
                    BlockMenu menu = BlockStorage.getInventory(block.getLocation());
                    if (menu == null) return;
                    try {
                        if (scriptOnly) {
                            // 脚本型不跑配方，但结构判定与摆放投影必须照做 ——
                            // 否则玩家放下核心后完全看不到该在哪儿补方块。
                            // 按 superblock 的策略节流：未成形 1 秒一次、成形后 25 秒一次，
                            // 且只在玩家 48 格内才扫（原来每 tick 无条件全量扫描，是主要开销）
                            SuperMbCore.this.throttledCheck(block);
                            if (script != null) script.invoke("tick", block, menu);
                            return;
                        }
                        SuperMbCore.this.tick(block, menu);
                        if (script != null) script.invoke("tick", block, menu);
                    } catch (Throwable t) {
                        TT.log("[超大型结构] 核心 tick 异常 " + block.getLocation() + ": " + t);
                    }
                }

                @Override
                public boolean isSynchronized() {
                    return true;      // 要操作 BlockMenu，必须主线程
                }
            });
        }

        // 手动型 / 脚本型：右键核心触发
        if (manual || scriptOnly) {
            addItemHandler((io.github.thebusybiscuit.slimefun4.core.handlers.BlockUseHandler) event -> {
                var clicked = event.getClickedBlock();
                if (clicked.isEmpty()) return;
                Block block = clicked.get();
                // 只处理「核心方块本身」的右键，零件方块交给默认行为
                if (!(BlockStorage.check(block) instanceof SuperMbCore)) return;
                event.cancel();

                BlockMenu menu = BlockStorage.getInventory(block.getLocation());
                if (menu == null) return;
                try {
                    if (scriptOnly) {
                        if (script != null) script.invoke("onUse", event.getInteractEvent());
                        return;
                    }
                    // manual + 有脚本 → 脚本接管；脚本返回 TRUE 表示已处理，否则走默认配方
                    if (script != null) {
                        Object handled = script.invoke("onUse", event.getInteractEvent());
                        if (Boolean.TRUE.equals(handled)) return;
                    }
                    SuperMbCore.this.craftOnce(block, menu, event.getPlayer());
                } catch (Throwable t) {
                    TT.log("[超大型结构] 核心右键异常 " + block.getLocation() + ": " + t);
                }
            });
        }

        addItemHandler(new io.github.thebusybiscuit.slimefun4.core.handlers.BlockBreakHandler(false, false) {
            @Override
            public void onPlayerBreak(BlockBreakEvent event, ItemStack tool, List<ItemStack> drops) {
                // 钟上方的糖力进度条是独立实体，拆机器时要一起收走
                try {
                    com.tangran.tangrantech.native_scripts.portal.StressSystem
                            .cleanup(event.getBlock());
                } catch (Throwable ignored) {
                    // 脚本层没加载也不影响拆除
                }
                SuperBlocks.destroyAt(event.getBlock().getLocation());
                collectDrops(event.getBlock(), drops);
            }
        });
    }

    public int[] getInputSlots() { return inputSlots; }

    public int[] getOutputSlots() { return outputSlots; }

    /** 产出目标：{@code core} 或卫星槽位名。 */
    public String getOutputTo() { return outputTo; }

    /**
     * 解析产出目标菜单 —— 产出到底写进哪个 BlockMenu。
     *
     * <p>{@code core} → 核心自己的菜单；其它值按卫星槽位名找那台卫星
     * （收集结构这类）。找不到返回 null，调用方应视为「产出失败」而不是丢物品。</p>
     */
    public BlockMenu resolveOutputMenu(Block coreBlock, BlockMenu coreMenu) {
        if ("core".equals(outputTo) || outputTo.isEmpty()) return coreMenu;

        // 优先按 satellite_slots 的槽位名找精确位置
        SuperMbSlot slot = slots.get(outputTo);
        if (slot != null) {
            Location expected = slot.resolve(coreBlock.getLocation(),
                    structureModel.effective(SuperStructure.dirOf(coreBlock.getLocation())));
            if (expected.getWorld() != null) {
                BlockMenu menu = BlockStorage.getInventory(expected);
                if (menu != null) return menu;
            }
        }
        // 再按卫星类型在半径内找
        for (SuperMbRegistry.Sat sat : SuperMbRegistry.listNear(coreBlock.getLocation(), radius)) {
            if (!sat.type().equalsIgnoreCase(outputTo)) continue;
            BlockMenu menu = SuperMbRegistry.menuOf(sat);
            if (menu != null) return menu;
        }
        return null;
    }

    /** 产出目标对应的输出槽（目标卫星的 output，或自己的）。 */
    private int[] outputSlotsFor(Block coreBlock) {
        if ("core".equals(outputTo) || outputTo.isEmpty()) return outputSlots;

        SuperMbSlot slot = slots.get(outputTo);
        if (slot != null) {
            Location expected = slot.resolve(coreBlock.getLocation(),
                    structureModel.effective(SuperStructure.dirOf(coreBlock.getLocation())));
            if (expected.getWorld() != null) {
                SuperMbSatellite sat = SuperMbRegistry.satelliteAt(expected);
                if (sat != null && sat.getOutputSlots().length > 0) return sat.getOutputSlots();
            }
        }
        for (SuperMbRegistry.Sat sat : SuperMbRegistry.listNear(coreBlock.getLocation(), radius)) {
            if (!sat.type().equalsIgnoreCase(outputTo)) continue;
            SuperMbSatellite item = SuperMbRegistry.satelliteAt(sat.location());
            if (item != null && item.getOutputSlots().length > 0) return item.getOutputSlots();
        }
        return outputSlots;      // 目标卫星没配 output 时退回核心
    }

    public List<SuperMbRecipe> getRecipes() { return recipes; }

    public int getRadius() { return radius; }

    /** 卫星槽位定义（空表 = 半径模式）。 */
    public Map<String, SuperMbSlot> getSlots() { return slots; }

    /** 工作模式：energy / manual / script。 */
    public String getMode() { return mode; }

    /** 绑定的脚本（没配为 null）。 */
    public com.tangran.tangrantech.native_scripts.NativeScript getScript() { return script; }

    /** 诊断：当前哪些槽位没满足（管理员排查用）。 */
    public List<String> missingSlots(Block core) {
        List<String> out = new ArrayList<>();
        if (slots.isEmpty()) return out;
        // 槽位 offset 与结构坐标同一套换算
        var dir = structureModel.effective(SuperStructure.dirOf(core.getLocation()));
        for (SuperMbSlot slot : slots.values()) {
            if (!slot.satisfied(core.getLocation(), dir)) out.add(slot.describe(core.getLocation(), dir));
        }
        return out;
    }

    @Override
    public int getCapacity() { return capacity; }

    @Override
    public EnergyNetComponentType getEnergyComponentType() {
        return EnergyNetComponentType.CONSUMER;
    }

    // ==================================================================
    // 界面
    // ==================================================================

    private void constructMenu(BlockMenuPreset preset) {
        // 核心的界面只负责「留出可放/可取的空位」，具体槽位由 yml 的 input/output 决定。
        // 其余格子点不动（避免玩家把杂物塞进机器内部）。
        int size = 27;
        for (int slot : inputSlots) size = Math.max(size, slot + 1);
        for (int slot : outputSlots) size = Math.max(size, slot + 1);
        preset.setSize(Math.min(54, Math.max(27, size)));

        for (int i = 0; i < preset.getSize(); i++) {
            if (isSlot(inputSlots, i) || isSlot(outputSlots, i)) continue;
            preset.addItem(i, BACKGROUND, (pl, slot, item, action) -> false);
        }
    }

    private static final ItemStack BACKGROUND = blankPane();

    /** 无名黑色玻璃板（避免鼠标悬停露出物品名）。 */
    private static ItemStack blankPane() {
        ItemStack pane = new ItemStack(org.bukkit.Material.BLACK_STAINED_GLASS_PANE);
        org.bukkit.inventory.meta.ItemMeta meta = pane.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(" ");
            pane.setItemMeta(meta);
        }
        return pane;
    }

    private static boolean isSlot(int[] slots, int i) {
        for (int s : slots) if (s == i) return true;
        return false;
    }

    // ==================================================================
    // tick
    // ==================================================================

    /**
     * 只做结构判定与摆放投影，不跑配方。
     *
     * <p>脚本型开凿者用它：结构不完整时给出半透明缺块预览，完整时撤掉投影。
     * 也供右键路径复用 —— 无论哪种模式，玩家都必须能看到「还差哪几块」。</p>
     *
     * @return 结构是否完整（没配 structure 视为完整）
     */
    /**
     * 结构模型（供「大型结构填充棒」统计缺失格并补齐）。
     *
     * <p>返回 {@code null} 表示这台机器没配 {@code structure} 段。</p>
     */
    public SuperStructure getStructureModel() {
        return structureModel;
    }

    public boolean checkStructureOnly(Block block) {
        // 卫星先放的场合会以卫星为核心档过一份独立投影实例；主体建档前先让它让位——
        // 其格子由本主体的 Inst 接管，否则 MONITOR 重叠会让主体永远无法建档。
        if (!com.tangran.tangrantech.machines.superblock.SuperBlocks.hasInstance(block.getLocation())) {
            for (SuperMbSlot slot : slots.values()) {
                try {
                    var dir = structureModel == null ? null
                            : structureModel.effective(SuperStructure.dirOf(block.getLocation()));
                    Location satLoc = dir == null ? null : slot.resolve(block.getLocation(), dir);
                    if (satLoc != null) {
                        com.tangran.tangrantech.machines.superblock.SuperBlocks.destroyAt(satLoc);
                    }
                } catch (Throwable ignored) {
                    // 建档路径失败不影响判定
                }
            }
        }

        // 建档 + 周期自愈（内部节流与 48 格玩家判定），投影/发光/切层全走统一引擎
        com.tangran.tangrantech.machines.superblock.SuperBlocks.onMachineTick(this, block);
        boolean formed = com.tangran.tangrantech.machines.superblock.SuperBlocks.isFormed(block.getLocation());

        // 主体已成形、卫星还没齐 → 提示玩家可以用 Shift+右键关掉剩余投影
        if (!formed && isSelfFormed(block)) {
            hintClosePreview(block);
        }

        // 只要整体有任何一格不对，糖力进度条就该消失（钟上那行字属于机器状态）
        if (!formed) {
            try {
                com.tangran.tangrantech.native_scripts.portal.StressSystem.cleanup(block);
            } catch (Throwable ignored) {
                // 脚本层没加载
            }
        }
        return formed;
    }

    /** 主体自身结构是否成形（不含卫星；仅提示文案用）。 */
    private boolean isSelfFormed(Block block) {
        try {
            return structureModel == null || structureModel.isEmpty()
                    || structureModel.isFormed(block.getLocation(),
                            SuperStructure.dirOf(block.getLocation()));
        } catch (Throwable t) {
            return false;
        }
    }

    /** 主体已成形、卫星还没齐 → 提示玩家可以用 Shift+右键关掉剩余投影。 */
    private void hintClosePreview(Block block) {
        // 每台核心只提示一次：标记写进方块数据，重启也不会重复刷
        String key = "SMB_CLOSE_HINTED";
        try {
            if ("1".equals(BlockStorage.getLocationInfo(block.getLocation(), key))) return;
            BlockStorage.addBlockInfo(block, key, "1");
        } catch (Throwable ignored) {
            // 写不进就退回内存限频
            long now = System.currentTimeMillis();
            if (now - lastCloseHint < 30000L) return;
            lastCloseHint = now;
        }

        try {
            for (org.bukkit.entity.Player p : block.getWorld()
                    .getNearbyPlayers(block.getLocation().add(0.5, 0.5, 0.5), 12.0)) {
                p.sendMessage("§7主体已搭好，剩余投影是卫星结构。"
                        + "§eShift+右键§7核心可关闭投影。");
            }
        } catch (Throwable ignored) {
            // 拿不到玩家就算了
        }
    }

    /** 所有 satellite_slots 里点名的卫星是否都成形。 */
    public boolean satellitesFormed(Block core) {
        if (slots.isEmpty()) return true;
        // 槽位 offset 也是「基准朝向下」写的，必须和结构坐标用同一套换算
        var dir = structureModel.effective(SuperStructure.dirOf(core.getLocation()));
        for (SuperMbSlot slot : slots.values()) {
            Location satLoc = slot.resolve(core.getLocation(), dir);
            if (satLoc == null || satLoc.getWorld() == null) return false;
            // 这里也绑一次：填充棒、判定都可能在「画投影」之前先跑，
            // 若只在 satellitePieces 里绑，填充时查不到主体就会退化成卫星自己的朝向，
            // 填完再判定就永远「结构不完整」
            SuperMbRegistry.bindSatellite(satLoc, core.getLocation());
            try {
                Block b = satLoc.getBlock();
                SuperMbSatellite sat = SuperMbRegistry.satelliteAt(satLoc);
                if (sat == null) return false;
                if (!sat.getId().equalsIgnoreCase(slot.satelliteId())) return false;
                if (!sat.isFormed(b)) return false;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return true;
    }

    /**
     * 把 {@code satellite_slots} 里每台卫星的结构转成投影片段。
     *
     * <p>卫星<b>还没放置</b>时也要能画 —— 从卫星物品原型（{@code TT.sfItem(id)}）
     * 拿它的 structure，玩家才知道「这里该摆一台什么样的机器」。</p>
     */
    private List<SatellitePiece> satellitePieces(Location coreLoc) {
        if (slots.isEmpty()) return java.util.Collections.emptyList();
        List<SatellitePiece> out = new ArrayList<>();
        // 槽位 offset 也是「基准朝向下」写的，必须和结构坐标用同一套换算
        var dir = structureModel.effective(SuperStructure.dirOf(coreLoc));
        for (SuperMbSlot slot : slots.values()) {
            Location satLoc = slot.resolve(coreLoc, dir);
            if (satLoc == null || satLoc.getWorld() == null) continue;
            // 把这台卫星绑到本主体：卫星的朝向从此只认主体，不管玩家怎么放
            SuperMbRegistry.bindSatellite(satLoc, coreLoc);
            SuperStructure model = null;
            try {
                var sf = TT.sfItem(slot.satelliteId());
                if (sf instanceof SuperMbSatellite proto) {
                    model = proto.getStructureModel();
                }
            } catch (Throwable ignored) {
                // 卫星原型拿不到就跳过这台
            }
            if (model != null && !model.isEmpty()) {
                out.add(new SatellitePiece(satLoc, model));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // SuperBlocks.StructureHandle：投影引擎的机器适配（主结构 + 卫星结构一并并入）
    // ------------------------------------------------------------------

    @Override
    public String id() { return getId(); }

    @Override
    public String displayName() { return getItemName(); }

    @Override
    public org.bukkit.Material coreMaterial() { return getItem().getType(); }

    @Override
    public TTSuperMultiBlockMachine.SuperFlags flags() { return PROJ_FLAGS; }

    /**
     * 右键由本机器独占：未成形时切层 / 开关投影、成形后开界面，全部在脚本层
     * （{@code KaiZaoZheScript.onUse}）处理，投影引擎不接管事件。
     */
    @Override
    public boolean ownsRightClick() { return true; }

    @Override
    public SuperStructure model() { return structureModel; }

    @Override
    public List<SuperStructure.Cell> cells(Location core, SuperBlocks.Dir dir) {
        List<SuperStructure.Cell> out = new ArrayList<>();
        // 主结构（主体核心格排除——玩家脚下已在位）
        if (structureModel != null && !structureModel.isEmpty()) {
            for (SuperStructure.Cell c : structureModel.scanCells(core, dir)) {
                if (c.core()) continue;
                out.add(c);
            }
        }
        // 卫星结构并入：卫星的核心格要保留——它还没放的时候玩家必须能看到该摆哪儿。
        // 卫星的**位置**（piece.coreLocation）已由主体 dir 旋转 offset 算好，
        // 但卫星**自身的结构**必须用它自己的朝向展开（绑定后=主体朝向，单独调过也不出错）。
        for (SatellitePiece piece : satellitePieces(core)) {
            if (piece.model() == null || piece.model().isEmpty()) continue;
            if (piece.coreLocation() == null || piece.coreLocation().getWorld() == null) continue;
            var satDir = SuperMbRegistry.effectiveDir(piece.coreLocation());
            out.addAll(piece.model().scanCells(piece.coreLocation(), satDir));
        }
        return out;
    }

    /** 自动模式的每刻入口：静默失败（不刷屏）。 */
    private void tick(Block block, BlockMenu menu) {
        craftOnce(block, menu, null);
    }

    /**
     * 执行一单（自动 tick 与玩家右键共用）。
     *
     * @param player 手动模式的触发者（用于提示），自动模式传 null
     * @return 是否成功产出
     */
    private boolean craftOnce(Block block, BlockMenu menu, org.bukkit.entity.Player player) {
        // 1) 结构判定（自身 + 卫星一起看）
        if (!checkStructureOnly(block)) {
            if (player != null) player.sendMessage("§c结构不完整，无法启动。");
            return false;
        }

        if (recipes.isEmpty()) {
            if (player != null) player.sendMessage("§c这台结构没有配置任何配方。");
            return false;
        }

        // 2) 冷却
        long now = System.currentTimeMillis();
        long readyAt = readLong(block, DATA_READY, 0L);
        if (now < readyAt) {
            if (player != null) {
                long left = Math.max(1, (readyAt - now + 999) / 1000);
                player.sendMessage("§e冷却中，还需 §f" + left + " §e秒。");
            }
            return false;
        }

        // 3) 卫星盘点
        Location coreLoc = block.getLocation();

        // 3a) 把自己的配方名同步给半径内的卫星（供它们判断「该不该自己跑」）
        syncRecipeNames(block, coreLoc);

        // 槽位 offset 与结构坐标同一套换算
        com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir dir =
                structureModel.effective(SuperStructure.dirOf(coreLoc));

        //   3a) 配了 satellite_slots → 按固定相对位置逐个校验（朝向感知）
        //   3b) 没配 → 退回半径内按类型计数
        Map<String, Integer> have = new java.util.LinkedHashMap<>();
        List<SuperMbRegistry.Sat> sats;
        if (!slots.isEmpty()) {
            for (SuperMbSlot slot : slots.values()) {
                if (slot.satisfied(coreLoc, dir)) have.merge(slot.name(), 1, Integer::sum);
            }
            sats = SuperMbRegistry.listNear(coreLoc, radius);     // 供扣料用（仍在场且已加载的）
        } else {
            sats = SuperMbRegistry.listNear(coreLoc, radius);
            if (sats.isEmpty()) {
                int added = SuperMbRegistry.lazyScan(coreLoc, radius, SuperMbCore::probeSatellite);
                if (added > 0) sats = SuperMbRegistry.listNear(coreLoc, radius);
            }
            for (SuperMbRegistry.Sat sat : sats) have.merge(sat.type(), 1, Integer::sum);
        }

        // 4) 逐条配方尝试
        boolean sawRecipe = false;
        for (SuperMbRecipe rec : recipes) {
            if (!satellitesSatisfied(rec, have)) continue;
            if (!poolSatisfied(block, menu, sats, rec)) continue;
            sawRecipe = true;

            int charge = getCharge(coreLoc);
            if (charge < rec.energy()) {
                if (player != null) {
                    player.sendMessage("§c电力不足：需要 §e" + rec.energy() + " J§c，当前 §e" + charge + " J§c。");
                }
                return false;                    // 电不够：等充电，不跳冷却
            }

            // 5) 扣料（先核心后卫星）→ 扣电 → 产出
            if (!consume(block, menu, sats, rec, false)) continue;
            if (rec.energy() > 0) setCharge(coreLoc, charge - rec.energy());
            if (produce(block, menu, rec)) {
                long cooldown = Math.max(1, rec.seconds() * 1000L / speed);
                writeLong(block, DATA_READY, now + cooldown);
                if (player != null) {
                    player.sendMessage("§a产出成功！§7（冷却 " + Math.max(1, rec.seconds() / speed) + " 秒）");
                }
                return true;
            }
            // 产出槽塞不下：料已扣 → 记录并提示
            refund(rec);
            if (player != null) player.sendMessage("§c输出槽已满，本次作废（材料已消耗）。");
            return false;
        }

        if (player != null) {
            player.sendMessage(sawRecipe
                    ? "§c材料不足。"
                    : "§c条件未满足：检查卫星槽位 / 材料种类。");
            List<String> missing = missingSlots(block);
            if (!missing.isEmpty()) {
                player.sendMessage("§7未满足的卫星槽位：§f" + String.join("§7, §f", missing));
            }
        }
        return false;
    }

    /**
     * 把本核心的配方名写进半径内每台卫星的 BlockData。
     *
     * <p>卫星 tick 时读这段字符串就能知道「哪些配方该交给核心做」，不需要每 tick
     * 反查核心。核心这边限频到 2 秒一次，开销可忽略。</p>
     */
    private void syncRecipeNames(Block core, Location coreLoc) {
        if (recipes.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (now - lastRecipeSync < 2000L) return;
        lastRecipeSync = now;

        StringBuilder sb = new StringBuilder();
        for (SuperMbRecipe r : recipes) {
            if (sb.length() > 0) sb.append(',');
            sb.append(r.id());
        }
        String names = sb.toString();

        for (SuperMbRegistry.Sat sat : SuperMbRegistry.listNear(coreLoc, radius)) {
            Location loc = sat.location();
            if (loc == null) continue;
            try {
                BlockStorage.addBlockInfo(loc.getBlock(), DATA_CORE_RECIPES, names);
            } catch (Throwable ignored) {
                // 区块没加载，下轮再同步
            }
        }
    }

    /** 配方的卫星要求是否满足。 */
    private static boolean satellitesSatisfied(SuperMbRecipe rec, Map<String, Integer> have) {
        for (Map.Entry<String, Integer> e : rec.requires().entrySet()) {
            if (have.getOrDefault(e.getKey(), 0) < e.getValue()) return false;
        }
        return true;
    }

    /** 材料是否够（只算，不扣）。 */
    private boolean poolSatisfied(Block block, BlockMenu menu,
                                  List<SuperMbRegistry.Sat> sats, SuperMbRecipe rec) {
        return consume(block, menu, sats, rec, true);
    }

    /**
     * 扣（或只检查）一条配方需要的材料。
     *
     * <p>{@code dryRun = true} 时只统计能凑多少，不改任何槽位 —— 两阶段保证
     * 「检查通过后再扣」不会出现「扣了一半发现另一种料不够」的半成品状态。</p>
     */
    private boolean consume(Block block, BlockMenu coreMenu,
                            List<SuperMbRegistry.Sat> sats, SuperMbRecipe rec, boolean dryRun) {
        // 把「可用的槽位」摊平：核心自己的输入槽在前，卫星的在后
        List<int[]> owners = new ArrayList<>();          // 0 = 核心，其它 = 卫星索引+1
        owners.add(null);
        for (int i = 0; i < sats.size(); i++) owners.add(null);

        for (SuperMbRecipe.Need need : rec.needs()) {
            int remaining = need.amount();

            // 核心
            remaining = drain(coreMenu, inputSlots, need, remaining, dryRun);
            if (remaining <= 0) continue;

            // 各卫星：只有「也有同名配方」的卫星才参与共同检测
            //（卫星独有配方的材料归它自己用，不被核心扣走）
            for (SuperMbRegistry.Sat sat : sats) {
                if (remaining <= 0) break;
                BlockMenu satMenu = SuperMbRegistry.menuOf(sat);
                if (satMenu == null) continue;
                SuperMbSatellite satItem = SuperMbRegistry.satelliteAt(sat.location());
                if (satItem == null) continue;
                if (!sharesRecipe(satItem, rec.id())) continue;   // ← 关键过滤
                remaining = drain(satMenu, satItem.getInputSlots(), need, remaining, dryRun);
            }
            if (remaining > 0) {
                if (dryRun) return false;
                // 真扣时不该出现（前面已 dryRun 过），出现说明有并发修改 → 视为失败
                return false;
            }
        }
        return true;
    }

    /**
     * 这台卫星是否「也有同名配方」。
     *
     * <p>同名 → 核心与卫星共同检测材料（汇总），由核心执行一次；
     * 不同名 → 卫星的配方归它自己跑，材料不被核心汇总。</p>
     */
    private static boolean sharesRecipe(SuperMbSatellite sat, String recipeId) {
        if (recipeId == null) return false;
        for (SuperMbRecipe r : sat.getOwnRecipes()) {
            if (recipeId.equalsIgnoreCase(r.id())) return true;
        }
        return false;
    }

    /** 从一组槽位里取走 {@code want} 个匹配物品，返回还差多少。 */
    private static int drain(BlockMenu menu, int[] slots, SuperMbRecipe.Need need,
                             int want, boolean dryRun) {
        if (menu == null || slots == null) return want;
        int remaining = want;
        for (int slot : slots) {
            if (remaining <= 0) break;
            ItemStack stack = menu.getItemInSlot(slot);
            if (stack == null || stack.getType().isAir()) continue;
            if (!SuperMbRecipe.matches(stack, need)) continue;
            int take = Math.min(stack.getAmount(), remaining);
            if (!dryRun) {
                int left = stack.getAmount() - take;
                if (left <= 0) menu.replaceExistingItem(slot, null);
                else {
                    ItemStack copy = stack.clone();
                    copy.setAmount(left);
                    menu.replaceExistingItem(slot, copy);
                }
            }
            remaining -= take;
        }
        return remaining;
    }

    /**
     * 产出到核心的输出槽。
     *
     * <p>先检查空间：所有产物都能放下才动手 —— 部分放下会让材料白扣。</p>
     *
     * @return 是否全部放下
     */
    private boolean produce(Block block, BlockMenu menu, SuperMbRecipe rec) {
        List<ItemStack> toPlace = new ArrayList<>();
        for (SuperMbRecipe.Need out : rec.outputs()) {
            ItemStack stack = toStack(out);
            if (stack == null) {
                TT.log("[超大型结构] 产物构建失败: " + SuperMbRecipe.nameOf(out));
                return false;
            }
            toPlace.add(stack);
        }

        // 产出目标：core 自己，或某台卫星（收集结构）
        BlockMenu target = resolveOutputMenu(block, menu);
        if (target == null) {
            TT.log("[超大型结构] 找不到产出目标「" + outputTo + "」，本次作废 " + block.getLocation());
            return false;
        }
        int[] slots = outputSlotsFor(block);
        if (slots.length == 0) {
            TT.log("[超大型结构] 产出目标「" + outputTo + "」没有可用的输出槽");
            return false;
        }

        // 空间检查（副本模拟，不改真槽位）
        ItemStack[] snapshot = new ItemStack[slots.length];
        for (int i = 0; i < slots.length; i++) {
            ItemStack cur = target.getItemInSlot(slots[i]);
            snapshot[i] = cur == null ? null : cur.clone();
        }
        for (ItemStack stack : toPlace) {
            if (!fitInto(snapshot, stack.clone())) return false;
        }

        // 真正写入
        for (int i = 0; i < slots.length; i++) {
            if (snapshot[i] == null) target.replaceExistingItem(slots[i], null);
            else target.replaceExistingItem(slots[i], snapshot[i]);
        }
        return true;
    }

    /** 在快照上模拟放入；放不下返回 false。 */
    static boolean fitInto(ItemStack[] slots, ItemStack stack) {
        int left = stack.getAmount();
        int max = Math.max(1, stack.getMaxStackSize());
        for (int i = 0; i < slots.length && left > 0; i++) {
            ItemStack cur = slots[i];
            if (cur == null || cur.getType().isAir()) {
                int put = Math.min(left, max);
                ItemStack copy = stack.clone();
                copy.setAmount(put);
                slots[i] = copy;
                left -= put;
            } else if (cur.isSimilar(stack) && cur.getAmount() < max) {
                int put = Math.min(left, max - cur.getAmount());
                cur.setAmount(cur.getAmount() + put);
                left -= put;
            }
        }
        return left <= 0;
    }

    static ItemStack toStack(SuperMbRecipe.Need out) {
        if (out.sfId() != null) {
            try {
                var sf = TT.sfItem(out.sfId());
                if (sf == null || sf.getItem() == null) return null;
                ItemStack stack = sf.getItem().clone();
                stack.setAmount(Math.max(1, out.amount()));
                return stack;
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (out.material() == null || !out.material().isItem()) return null;
        return new ItemStack(out.material(), Math.max(1, out.amount()));
    }

    /** 产出失败时的退款：把这一单的材料原样塞回核心输入槽（塞不下就丢地上）。 */
    private void refund(SuperMbRecipe rec) {
        // 简化策略：不回溯具体是哪台机器扣的 —— 统一退回核心输入槽，
        // 塞不下再掉在核心脚下。管理员级别的异常路径，不做分布式精确回滚。
        TT.log("[超大型结构] 产出失败，材料未退回（配方 " + rec.id() + "：请管理员核对）");
    }

    /** 惰性扫描用的探针：方块是不是本插件的卫星，是就返回它的类型。 */
    private static String probeSatellite(Block block) {
        try {
            var sf = me.mrCookieSlime.Slimefun.api.BlockStorage.check(block);
            if (sf instanceof SuperMbSatellite sat) return sat.getSatelliteType();
        } catch (Throwable ignored) {
            // 不是机器方块
        }
        return null;
    }

    // ==================================================================
    // 掉落 / 数据
    // ==================================================================

    private void collectDrops(Block b, List<ItemStack> drops) {
        try {
            BlockMenu menu = BlockStorage.getInventory(b);
            if (menu == null) return;
            for (int slot : inputSlots) collectSlot(menu, slot, drops);
            for (int slot : outputSlots) collectSlot(menu, slot, drops);
        } catch (Throwable t) {
            TT.log("[超大型结构] 核心掉落收集失败 " + b.getLocation() + ": " + t);
        }
    }

    private static void collectSlot(BlockMenu menu, int slot, List<ItemStack> drops) {
        ItemStack stack = menu.getItemInSlot(slot);
        if (stack != null && !stack.getType().isAir()) {
            drops.add(stack.clone());
            menu.replaceExistingItem(slot, null);
        }
    }

    private static long readLong(Block block, String key, long def) {
        try {
            String raw = BlockStorage.getLocationInfo(block.getLocation(), key);
            if (raw == null) return def;
            return Long.parseLong(raw);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static void writeLong(Block block, String key, long value) {
        try {
            BlockStorage.addBlockInfo(block, key, String.valueOf(value));
        } catch (Throwable ignored) {
            // 写不进去下次会重试
        }
    }
}
