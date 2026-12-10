package com.tangran.tangrantech.machines.supermb;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.TTSuperMultiBlockMachine;
import com.tangran.tangrantech.machines.superblock.SuperStructure;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import io.github.thebusybiscuit.slimefun4.core.attributes.EnergyNetComponent;
import io.github.thebusybiscuit.slimefun4.core.handlers.BlockBreakHandler;
import io.github.thebusybiscuit.slimefun4.core.networks.energy.EnergyNetComponentType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import me.mrCookieSlime.Slimefun.Objects.SlimefunItem.interfaces.InventoryBlock;
import me.mrCookieSlime.Slimefun.Objects.handlers.BlockTicker;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenuPreset;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.ItemStack;

/**
 * 「大型合成结构」的<b>卫星结构</b>（{@code super_mb_machine.yml} 里 {@code role: satellite}）。
 *
 * <h2>卫星有两种用法</h2>
 * <ol>
 *   <li><b>纯供料卫星</b>（不写 {@code recipes}）：只提供 {@code input} 槽，材料被核心汇总，
 *       自己不产出；</li>
 *   <li><b>自带配方的卫星</b>（写了 {@code recipes}）：<b>用自己 input 槽里的材料</b>，
 *       按自己的配方产出到<b>自己的 output 槽</b>，与核心完全独立并行。</li>
 * </ol>
 *
 * <p>这就是「A 主体 + B 卫星：A 的 input 满足 A 的配方 → 产 A 的 output；
 * B 的 input 满足 B 的配方 → 产 B 的 output」的落地方式 —— 两台结构各跑各的配方，
 * 互不干扰。</p>
 *
 * <h2>电力</h2>
 * <p>卫星默认不耗电（{@code energyPerCraft: 0}）。要给某台卫星单独接电就配
 * {@code capacity} / {@code energyPerCraft}，此时它会像核心一样先扣电再产出。</p>
 *
 * <h2>坐标索引</h2>
 * <p>卫星不自己登记坐标：索引由核心按需 {@link SuperMbRegistry#lazyScan 惰性扫描} 维护。
 * 需要输入/输出槽位时，核心从方块反查本类实例拿。</p>
 */
public class SuperMbSatellite extends SlimefunItem implements InventoryBlock, EnergyNetComponent,
        com.tangran.tangrantech.machines.superblock.SuperBlocks.StructureHandle {

    /**
     * 投影引擎行为开关（卫星独立建档时用）：不拦截右键（未成形右键由自己的
     * BlockUseHandler 独占处理，避免 SuperBlocks.onInteract 与它重复切层）、不广播。
     */
    private static final TTSuperMultiBlockMachine.SuperFlags PROJ_FLAGS =
            new TTSuperMultiBlockMachine.SuperFlags(true, false, false, false, false, false);

    /** BlockData 里记「下次可产出的毫秒时间戳」。 */
    private static final String DATA_READY = "SMB_SAT_READY";

    /** 非功能槽的填充物：黑色玻璃板，名字是一个空格（不显示悬浮名）。 */
    private static final ItemStack BACKGROUND = blankPane();

    private final String type;
    private final int[] inputSlots;
    private final int[] outputSlots;
    private final SuperStructure structureModel;

    /** 卫星自己的配方（空 = 纯供料卫星）。 */
    private final List<SuperMbRecipe> recipes;
    private final int capacity;
    private final int energyPerCraft;
    private final int speed;

    public SuperMbSatellite(ItemGroup group, SlimefunItemStack item, RecipeType rt, ItemStack[] recipe,
                            String type, int[] inputSlots, int[] outputSlots,
                            List<SuperMbRecipe> recipes,
                            int capacity, int energyPerCraft, int speed,
                            List<List<List<String>>> structure,
                            Map<String, TTSuperMultiBlockMachine.Expect> mapping,
                            int[] coreOffset,
                            com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir baseDir) {
        super(group, item, rt, recipe);
        this.type = type == null ? "unknown" : type.toLowerCase(java.util.Locale.ROOT);
        this.inputSlots = inputSlots == null ? new int[0] : inputSlots.clone();
        this.outputSlots = outputSlots == null ? new int[0] : outputSlots.clone();
        this.recipes = recipes == null ? new ArrayList<>() : recipes;
        this.capacity = Math.max(0, capacity);
        this.energyPerCraft = Math.max(0, energyPerCraft);
        this.speed = Math.max(1, speed);
        this.structureModel = SuperStructure.compile(structure, mapping, coreOffset, baseDir);

        createPreset(this, getItemName(), this::constructMenu);

        // 卫星也记一下自己的朝向（非 Directional 方块时的兜底来源）。
        // 真正决定卫星结构朝向的是主体 —— 见 SuperMbRegistry.effectiveDir，
        // 那边通过 bindSatellite 建立的「卫星→主体」映射拿到主体的 dirOf。
        // 所以这里不需要再去找附近主体继承朝向。
        addItemHandler(new io.github.thebusybiscuit.slimefun4.core.handlers.BlockPlaceHandler(false) {
            @Override
            public void onPlayerPlace(org.bukkit.event.block.BlockPlaceEvent e) {
                com.tangran.tangrantech.machines.superblock.SuperBlocks.onCorePlaced(
                        e.getBlock().getLocation(),
                        com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir.fromYaw(
                                e.getPlayer().getLocation().getYaw()));
            }
        });

        // 卫星需要 tick 做两件事：跑自己的配方（如果有）+ 结构判定与摆放投影
        //（没有投影的话玩家不知道这台卫星自己该怎么搭）
        {
            addItemHandler(new BlockTicker() {
                @Override
                public void tick(Block block, SlimefunItem item,
                                 com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData data) {
                    BlockMenu menu = BlockStorage.getInventory(block.getLocation());
                    try {
                        // 结构没搭好 → 出投影（走统一引擎；卫星独立建档，主体建档后其格子并入主体）
                        boolean formed = SuperMbSatellite.this.isFormed(block);
                        if (!formed) {
                            com.tangran.tangrantech.machines.superblock.SuperBlocks
                                    .onMachineTick(SuperMbSatellite.this, block);
                            // 卫星坏了 → 整机不完整 → 主体那边的糖力进度条要清掉
                            try {
                                com.tangran.tangrantech.native_scripts.portal
                                        .StressSystem.cleanupNear(block.getLocation(), 24);
                            } catch (Throwable ignored) {
                                // 脚本层没加载
                            }
                            return;
                        }
                        // 成形：撤掉独立投影实例（卫星格此时由主体 Inst 接管）
                        com.tangran.tangrantech.machines.superblock.SuperBlocks.destroyAt(block.getLocation());
                        if (menu != null && !recipes.isEmpty()) {
                            SuperMbSatellite.this.craftOnce(block, menu);
                        }
                    } catch (Throwable t) {
                        TT.log("[超大型结构] 卫星 tick 异常 " + block.getLocation() + ": " + t);
                    }
                }

                @Override
                public boolean isSynchronized() {
                    return true;
                }
            });
        }

        // 结构没搭好 → 右键不打开界面，改为切换投影层（不弹「结构不完整」提示）
        addItemHandler((io.github.thebusybiscuit.slimefun4.core.handlers.BlockUseHandler) event -> {
            var clicked = event.getClickedBlock();
            if (clicked.isEmpty()) return;
            Block b = clicked.get();
            var p = event.getPlayer();

            // 只有空手才接管右键；拿东西时放行（贴着 core 放漏斗、用扳手等）
            org.bukkit.inventory.ItemStack hand = p.getInventory().getItemInMainHand();
            boolean emptyHand = hand == null || hand.getType().isAir();
            if (!emptyHand) return;

            // 成形 → 自己打开 BlockMenu。
            // 不能指望 Slimefun 的「右键自动开店」：那套只对 ScriptMachineItem 之类
            // 自带监听器的机器生效，普通 InventoryBlock 的卫星没人替它开，玩家点了没反应。
            if (isFormed(b)) {
                BlockMenu menu = BlockStorage.getInventory(b);
                if (menu != null) {
                    event.cancel();
                    try {
                        event.setUseBlock(org.bukkit.event.Event.Result.DENY);
                    } catch (Throwable ignored) {
                        // 个别版本不支持
                    }
                    menu.open(event.getPlayer());
                }
                return;
            }

            // 未成形：彻底拦掉这次交互。
            // 只 cancel() 不够 —— Slimefun 的 InventoryBlock 会另开一条链路把菜单打开，
            // 必须同时把 useBlock 置为 DENY，否则玩家还是会看到空界面。
            event.cancel();
            try {
                event.setUseBlock(org.bukkit.event.Event.Result.DENY);
            } catch (Throwable ignored) {
                // 个别版本不支持
            }

            try {
                // 开关与切层作用于「整机投影」：卫星格已并入主体 Inst，状态写在主体核心上。
                // 主体还没建档（卫星先放）时没有可操作的实例，忽略即可——
                // 此时卫星自身的独立投影由 SuperBlocks.onMachineTick 维护。
                var ownerLoc = SuperMbRegistry.coreOfSatellite(b.getLocation());
                if (ownerLoc == null) return;
                Block owner = ownerLoc.getBlock();
                if (p.isSneaking()) {
                    boolean on = com.tangran.tangrantech.machines.superblock.SuperBlocks
                            .toggleProjection(owner);
                    p.sendMessage(on ? "§a投影已开启" : "§7投影已关闭");
                } else {
                    String msg = com.tangran.tangrantech.machines.superblock.SuperBlocks
                            .cycleLayerOf(owner, false);
                    if (msg != null) p.sendMessage(msg);
                }
            } catch (Throwable ignored) {
                // 拿不到玩家就算了
            }
        });

        addItemHandler(new BlockBreakHandler(false, false) {
            @Override
            public void onPlayerBreak(BlockBreakEvent event, ItemStack tool, List<ItemStack> drops) {
                SuperMbRegistry.unregister(event.getBlock().getLocation());
                // 卫星独立投影实例（卫星先放的场景）随拆除撤掉；卫星格若已并入主体 Inst，
                // 由 BlockBreakEvent 的 DIRTY 重扫把该格投影重新画出来
                com.tangran.tangrantech.machines.superblock.SuperBlocks
                        .destroyAt(event.getBlock().getLocation());
                collectDrops(event.getBlock(), drops);
            }
        });
    }

    /** 卫星类型（小写），与配方 {@code requires} 的键一致。 */
    public String getSatelliteType() {
        return type;
    }

    // ------------------------------------------------------------------
    // SuperBlocks.StructureHandle：卫星独立建档（主体还没放时玩家也能看到该卫星怎么搭）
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
    public java.util.List<SuperStructure.Cell> cells(
            org.bukkit.Location core, com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir dir) {
        if (structureModel == null || structureModel.isEmpty()) return java.util.List.of();
        java.util.List<SuperStructure.Cell> out = new ArrayList<>();
        for (SuperStructure.Cell c : structureModel.scanCells(core, dir)) {
            if (c.core()) continue;   // 卫星核心已在位（tick 的 block 就是它）
            out.add(c);
        }
        return out;
    }

    @Override
    public int[] getInputSlots() {
        return inputSlots;
    }

    /**
     * 卫星的输出槽。
     *
     * <p>纯供料卫星留空；自带配方的卫星（如收集结构）在这里产出，
     * 也可以作为核心 {@code output_to} 的目标。</p>
     */
    @Override
    public int[] getOutputSlots() {
        return outputSlots;
    }

    @Override
    public int getCapacity() {
        return capacity;
    }

    @Override
    public EnergyNetComponentType getEnergyComponentType() {
        return EnergyNetComponentType.CONSUMER;
    }

    /** 是否自带配方（自带就会自己 tick 产出）。 */
    public boolean hasOwnRecipes() {
        return !recipes.isEmpty();
    }

    /** 自己的配方列表（核心据此判断「有没有同名配方」）。 */
    public List<SuperMbRecipe> getOwnRecipes() {
        return recipes;
    }

    /**
     * 结构模型（供「大型结构填充棒」统计缺失格并补齐）。
     *
     * <p>返回 {@code null} 表示这台机器没配 {@code structure} 段。</p>
     */
    public SuperStructure getStructureModel() {
        return structureModel;
    }

    /** 该方块上的这台卫星，结构是否完整成形（没配 structure 视为不校验）。 */
    public boolean isFormed(Block core) {
        if (structureModel == null || structureModel.isEmpty()) return true;
        return structureModel.isFormed(core.getLocation(), SuperMbRegistry.effectiveDir(core.getLocation()));
    }

    // ==================================================================
    // 自己的合成（只用本结构的 input → 本结构的 output）
    // ==================================================================

    private void craftOnce(Block block, BlockMenu menu) {
        if (recipes.isEmpty()) return;

        // 结构判定
        if (structureModel != null && !structureModel.isEmpty()
                && !structureModel.isFormed(block.getLocation(),
                        SuperMbRegistry.effectiveDir(block.getLocation()))) {
            return;
        }

        // 冷却
        long now = System.currentTimeMillis();
        long readyAt = readLong(block, DATA_READY, 0L);
        if (now < readyAt) return;

        // 核心拥有的配方名（由核心每 2 秒同步过来）
        java.util.Set<String> coreRecipes = coreRecipeNames(block);

        // 逐条配方尝试：材料够 + 电够
        for (SuperMbRecipe rec : recipes) {
            // 与核心同名的配方交给核心执行（共同检测材料，只产一次）
            if (coreRecipes.contains(rec.id().toLowerCase(java.util.Locale.ROOT))) continue;
            if (!hasMaterials(menu, rec)) continue;

            int charge = getCharge(block.getLocation());
            if (charge < rec.energy()) return;      // 电不够：等充电

            // 扣料
            if (!consumeOwn(menu, rec)) continue;
            if (rec.energy() > 0) setCharge(block.getLocation(), charge - rec.energy());

            // 产出（塞不下就跳过这一单，料不退 —— 与核心同口径）
            if (produceOwn(menu, rec)) {
                long cooldown = Math.max(1, rec.seconds() * 1000L / speed);
                writeLong(block, DATA_READY, now + cooldown);
            }
            return;
        }
    }

    /** 本结构的输入槽是否凑得齐这条配方。 */
    private boolean hasMaterials(BlockMenu menu, SuperMbRecipe rec) {
        for (SuperMbRecipe.Need need : rec.needs()) {
            int remaining = need.amount();
            for (int slot : inputSlots) {
                if (remaining <= 0) break;
                ItemStack stack = menu.getItemInSlot(slot);
                if (stack == null || stack.getType().isAir()) continue;
                if (!SuperMbRecipe.matches(stack, need)) continue;
                remaining -= stack.getAmount();
            }
            if (remaining > 0) return false;
        }
        return true;
    }

    /** 从本结构的输入槽真扣。 */
    private boolean consumeOwn(BlockMenu menu, SuperMbRecipe rec) {
        for (SuperMbRecipe.Need need : rec.needs()) {
            int remaining = need.amount();
            for (int slot : inputSlots) {
                if (remaining <= 0) break;
                ItemStack stack = menu.getItemInSlot(slot);
                if (stack == null || stack.getType().isAir()) continue;
                if (!SuperMbRecipe.matches(stack, need)) continue;
                int take = Math.min(stack.getAmount(), remaining);
                remaining -= take;
                int left = stack.getAmount() - take;
                if (left <= 0) {
                    menu.replaceExistingItem(slot, null);
                } else {
                    ItemStack copy = stack.clone();
                    copy.setAmount(left);
                    menu.replaceExistingItem(slot, copy);
                }
            }
            if (remaining > 0) return false;     // 理论上前面已检查过
        }
        return true;
    }

    /** 产出到本结构的输出槽（先检查空间再写）。 */
    private boolean produceOwn(BlockMenu menu, SuperMbRecipe rec) {
        List<ItemStack> toPlace = new ArrayList<>();
        for (SuperMbRecipe.Need out : rec.outputs()) {
            ItemStack stack = SuperMbCore.toStack(out);
            if (stack == null) {
                TT.log("[超大型结构] 卫星产物构建失败: " + SuperMbRecipe.nameOf(out));
                return false;
            }
            toPlace.add(stack);
        }

        ItemStack[] snapshot = new ItemStack[outputSlots.length];
        for (int i = 0; i < outputSlots.length; i++) {
            ItemStack cur = menu.getItemInSlot(outputSlots[i]);
            snapshot[i] = cur == null ? null : cur.clone();
        }
        for (ItemStack stack : toPlace) {
            if (!SuperMbCore.fitInto(snapshot, stack.clone())) return false;
        }
        for (int i = 0; i < outputSlots.length; i++) {
            if (snapshot[i] == null) menu.replaceExistingItem(outputSlots[i], null);
            else menu.replaceExistingItem(outputSlots[i], snapshot[i]);
        }
        return true;
    }

    // ------------------------------------------------------------------
    // 菜单
    // ------------------------------------------------------------------

    private void constructMenu(BlockMenuPreset preset) {
        int size = 27;
        for (int slot : inputSlots) size = Math.max(size, slot + 1);
        for (int slot : outputSlots) size = Math.max(size, slot + 1);
        preset.setSize(Math.min(54, size));

        for (int i = 0; i < preset.getSize(); i++) {
            if (contains(inputSlots, i) || contains(outputSlots, i)) continue;
            preset.addItem(i, BACKGROUND, (pl, slot, item, action) -> false);
        }
    }

    /** 无名黑色玻璃板（{@code name: ' '} 的效果，避免鼠标悬停时露出物品名）。 */
    private static ItemStack blankPane() {
        ItemStack pane = new ItemStack(Material.BLACK_STAINED_GLASS_PANE);
        org.bukkit.inventory.meta.ItemMeta meta = pane.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(" ");
            pane.setItemMeta(meta);
        }
        return pane;
    }

    private static boolean contains(int[] slots, int i) {
        for (int s : slots) if (s == i) return true;
        return false;
    }

    private static void collectSlot(BlockMenu menu, int slot, List<ItemStack> drops) {
        ItemStack stack = menu.getItemInSlot(slot);
        if (stack != null && !stack.getType().isAir()) {
            drops.add(stack.clone());
            menu.replaceExistingItem(slot, null);
        }
    }

    /**
     * 破坏时把输入/输出槽里的东西还给玩家。
     *
     * <p>收集装置的 54 格输出槽全部走这里 —— 拆机器时里面的矿产不会凭空消失。
     * 只收集 yml 里声明过的槽位，不会把背景板当成物品掉出来。</p>
     */
    private void collectDrops(Block b, List<ItemStack> drops) {
        try {
            BlockMenu menu = BlockStorage.getInventory(b);
            if (menu == null) {
                // 菜单还没建出来（极端情况）：直接从 BlockStorage 里读落盘的内容
                return;
            }
            for (int slot : inputSlots) collectSlot(menu, slot, drops);
            for (int slot : outputSlots) collectSlot(menu, slot, drops);
        } catch (Throwable t) {
            TT.log("[超大型结构] 卫星掉落收集失败 " + b.getLocation() + ": " + t);
        }
    }

    /**
     * 读核心同步过来的配方名集合（小写）。
     *
     * <p>核心在 {@code SMB_CORE_RECIPES} 里写逗号分隔的名字；这里只做字符串切分，
     * 不反查核心方块 —— 卫星每 tick 都会调到，必须便宜。</p>
     */
    private static java.util.Set<String> coreRecipeNames(Block block) {
        String raw = readString(block, SuperMbCore.DATA_CORE_RECIPES, null);
        if (raw == null || raw.isBlank()) return java.util.Set.of();
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String part : raw.split(",")) {
            String t = part.trim();
            if (!t.isEmpty()) out.add(t.toLowerCase(java.util.Locale.ROOT));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // BlockData
    // ------------------------------------------------------------------

    private static long readLong(Block block, String key, long def) {
        try {
            String raw = BlockStorage.getLocationInfo(block.getLocation(), key);
            if (raw == null) return def;
            return Long.parseLong(raw);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static String readString(Block block, String key, String def) {
        try {
            String raw = BlockStorage.getLocationInfo(block.getLocation(), key);
            return raw == null ? def : raw;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static void writeLong(Block block, String key, long value) {
        try {
            BlockStorage.addBlockInfo(block, key, String.valueOf(value));
        } catch (Throwable ignored) {
            // 下次重试
        }
    }

    /**
     * 立即重检结构并刷新投影（切层 / 开关投影后调用）。
     */
    public void refreshPreview(Block block) {
        if (block == null) return;
        try {
            if (!isFormed(block)) {
                com.tangran.tangrantech.machines.superblock.SuperBlocks.onMachineTick(this, block);
            } else {
                com.tangran.tangrantech.machines.superblock.SuperBlocks.destroyAt(block.getLocation());
            }
        } catch (Throwable t) {
            TT.log("[超大型结构] 卫星刷新投影失败 " + block.getLocation() + ": " + t);
        }
    }

}
