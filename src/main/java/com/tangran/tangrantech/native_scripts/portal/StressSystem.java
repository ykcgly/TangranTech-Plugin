package com.tangran.tangrantech.native_scripts.portal;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.geo.GeoChunkTable;
import com.tangran.tangrantech.machines.geo.GeoResource;
import com.tangran.tangrantech.machines.geo.ProbeIndex;
import com.tangran.tangrantech.machines.supermb.SuperMbCore;
import com.tangran.tangrantech.machines.supermb.SuperMbRegistry;
import com.tangran.tangrantech.machines.superblock.SuperStructure;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/**
 * 开凿者的<b>应力系统</b>（人力驱动，不用粘液科技电力）。
 *
 * <h2>sN 是什么</h2>
 * <p><b>sN = sugar Newton（糖力）</b>：{@code s} 取自 sugar（糖），{@code N} 是牛顿（力的单位）。
 * 本结构的"力"由玩家体内的糖分驱动 —— 不接电网、不吃 FE，纯粹靠糖力推着开凿者干活。</p>
 *
 * <h2>玩法</h2>
 * <ol>
 *   <li>玩家在开凿者界面里选好「探测器 → 区块 → 资源」；</li>
 *   <li>疯狂右键<b>拉杆</b>（应力装置的 {@code sa1}）：每拉一次 <b>+1 sN</b>（1 糖力）；</li>
 *   <li>钟（{@code sa2}）上方浮起一条进度条，像炼药系统一样实时增长；</li>
 *   <li>攒满 <b>40 sN</b> → 开采 1 个该资源 → 物品直接进<b>普通箱子</b>（{@code ka2}）→ 进度归零。</li>
 * </ol>
 *
 * <p>糖力只增不减（不衰减、不掉电）：拉多少存多少，玩家松手不会损失进度。</p>
 *
 * <h2>力源是可插拔的</h2>
 * <p>拉杆只是<b>目前唯一</b>的力源，不是唯一可能。任何东西只要能算出「这一刻提供了多少 sN」，
 * 就能调 {@link #addStress(Block, int)} 把糖力注进某个开凿者：</p>
 * <ul>
 *   <li>拉杆（现在的实现）：每次右键 +1 sN；</li>
 *   <li>动力系统（以后要做的，类似机械动力 Create 的应力）：按转速/扭矩算出每秒产出的 sN，
 *       在自己的 tick 里调 {@code addStress(core, perTick)}；</li>
 *   <li>脚本 / 命令 / 事件驱动：直接调同一个入口。</li>
 * </ul>
 * <p>开凿者本身只关心「当前 sN 够不够 40」，完全不关心力从哪来。</p>
 *
 * <h2>进度条为什么用 TextDisplay</h2>
 * <p>钟是原版方块，改不了它的外观。用一个悬浮的 {@link TextDisplay} 挂在钟上方，
 * 每次拉杆只改一行文本，开销可以忽略；结构被拆或采满时移除实体。</p>
 */
public final class StressSystem {

    /** 一次开凿需要的糖力（sN = sugar Newton）。 */
    public static final int REQUIRED = 40;

    /** 拉一次拉杆提供的糖力。 */
    public static final int PER_PULL = 1;

    // BlockData 键
    static final String DATA_STRESS = "SMB_STRESS";           // 当前力度
    static final String DATA_PROBE = "SMB_PROBE";             // 选中的探测器 "world:x:y:z"
    static final String DATA_RESOURCE = "SMB_RESOURCE";       // 选中的资源 id
    static final String DATA_MINED_PREFIX = "SMB_MINED_";     // 已采走的数量（按资源 id 后缀）

    /** 悬浮进度条实体（开凿者方块坐标 → TextDisplay）。 */
    private static final Map<String, TextDisplay> BARS = new ConcurrentHashMap<>();

    private StressSystem() {}

    // ==================================================================
    // 拉杆
    // ==================================================================

    /**
     * 玩家右键拉杆 → 力度 +1 → 满 40 就开采一次。
     *
     * @return 是否由本系统处理（true = 已消耗这次点击）
     */
    /** 拉杆节流：同一玩家对同一核心的最小间隔（毫秒）。快速连点会被直接丢弃。 */
    private static final long LEVER_COOLDOWN_MS = 90L;
    private static final Map<String, Long> LAST_PULL = new java.util.concurrent.ConcurrentHashMap<>();

    public static boolean onLever(Player player, Block lever) {
        if (lever == null || lever.getType() != Material.LEVER) return false;

        Block core = findCore(lever);
        if (core == null) return false;

        // 节流：连点时直接吞掉，不做任何结构校验与写库 —— 那几个步骤才是卡顿来源
        String throttleKey = player.getUniqueId() + "@" + key(core);
        long now = System.currentTimeMillis();
        Long last = LAST_PULL.get(throttleKey);
        if (last != null && now - last < LEVER_COOLDOWN_MS) return true;
        LAST_PULL.put(throttleKey, now);
        if (LAST_PULL.size() > 512) LAST_PULL.clear();   // 防御性清理

        SuperMbCore coreItem = coreOf(core);
        if (coreItem == null) return false;

        // 结构检查走缓存：缺失判定要把主体 6×6×3 + 两台卫星各扫一遍
        // （约 170 次方块查询 + BlockData 比对），连点时这是比进度条更大的开销。
        StructState st = structState(core, coreItem);
        if (st.missing() != null) {
            tell(player, "§c结构不完整（" + st.missing() + "），拉杆拉不动。");
            return true;
        }

        // 收集装置满了就别让玩家白拉 —— 满仓时拉杆直接拒绝并提示
        if (!st.hasRoom()) {
            tell(player, "§c收集装置已满，请先清理再拉杆。");
            return true;
        }

        // 走统一的注入入口：拉杆只是众多力源之一
        String result = addStress(core, PER_PULL);
        if (result != null) tell(player, result);
        return true;
    }

    /**
     * 往一台开凿者注入糖力（<b>所有力源的统一入口</b>）。
     *
     * <p>满了会自动开采一次并把进度归零。任何力源 —— 拉杆、将来的动力系统、
     * 脚本 —— 都只需要调这一个方法，不必关心开凿者内部状态。</p>
     *
     * @param core   开凿者核心方块
     * @param amount 本次注入的 sN（&gt;0）
     * @return 需要提示玩家的文本；没有事件发生返回 null
     */
    public static String addStress(Block core, int amount) {
        if (core == null || amount <= 0) return null;
        SuperMbCore coreItem = coreOf(core);
        if (coreItem == null) return null;

        int stress = readInt(core, DATA_STRESS, 0) + amount;
        String result = null;

        if (stress >= REQUIRED) {
            result = mineOnce(core, coreItem);
            stress = 0;
            clearBar(core);           // 采完清掉进度条，下次重来
        }

        writeInt(core, DATA_STRESS, Math.min(stress, REQUIRED));
        if (stress > 0) updateBar(core, stress);
        return result;
    }

    /** 当前糖力（界面 / 诊断用）。 */
    public static int stressOf(Block core) {
        return readInt(core, DATA_STRESS, 0);
    }

    // ==================================================================
    // 开采
    // ==================================================================

    /**
     * 开采一次：扣 1 个储量、把产物塞进收集箱子。
     *
     * @return 给玩家的提示；失败返回 null（静默）
     */
    private static String mineOnce(Block core, SuperMbCore coreItem) {
        String probeKey = read(core, DATA_PROBE, null);
        String resourceId = read(core, DATA_RESOURCE, null);

        if (probeKey == null || resourceId == null) {
            return "§e糖力已满，但没有选定资源（右键开凿者选择探测器与资源）。";
        }

        Location probeLoc = parseLoc(probeKey);
        if (probeLoc == null || probeLoc.getWorld() == null) {
            return "§c记录的地形探测器已失效。";
        }
        if (!probeLoc.getWorld().isChunkLoaded(probeLoc.getBlockX() >> 4, probeLoc.getBlockZ() >> 4)) {
            return "§c地形探测器所在区块未加载。";
        }

        Block probe = probeLoc.getBlock();
        String probeId;
        try {
            probeId = BlockStorage.checkID(probe);
        } catch (Throwable ignored) {
            probeId = null;
        }
        if (probeId == null || !"TR_DXTCQ".equalsIgnoreCase(probeId)) {
            return "§c地形探测器已被拆除。";
        }

        // 该区块的总储量（确定性生成）
        GeoChunkTable.Table table = GeoChunkTable.forLocation(probeLoc);
        int total = table.amountOf(resourceId);
        if (total <= 0) {
            return "§c该区块测不到这个资源了。";
        }

        // 已采走多少：记在「世界+区块+资源」上，同区块所有开凿者共享同一份账
        String world = probeLoc.getWorld().getName();
        int cx = probeLoc.getBlockX() >> 4;
        int cz = probeLoc.getBlockZ() >> 4;
        int mined = ProbeIndex.minedOf(world, cx, cz, resourceId);
        int remain = total - mined;
        if (remain <= 0) {
            return "§c这个区块的资源已经采完了。";
        }

        GeoResource res = GeoChunkTable.resourceOf(resourceId);
        if (res == null) {
            return "§c资源定义已不存在：" + resourceId;
        }
        ItemStack loot = res.produce(1);
        if (loot == null) {
            return "§c产物构建失败：" + resourceId;
        }

        // 塞进收集箱子
        Block chest = findChest(core, coreItem);
        if (chest == null) {
            return "§c找不到收集装置的箱子。";
        }
        // 收集装置是本插件的机器：走它的 BlockMenu（54 格），而不是原版容器
        BlockMenu satMenu = BlockStorage.getInventory(chest);
        if (satMenu == null) {
            return "§c收集装置没有可用的库存（结构未成形或方块未加载）。";
        }
        SlimefunItem satItem = BlockStorage.check(chest);
        if (!(satItem instanceof com.tangran.tangrantech.machines.supermb.SuperMbSatellite sat)) {
            return "§c收集装置的核心方块不是收集结构。";
        }
        int[] outSlots = sat.getOutputSlots();
        if (outSlots.length == 0) {
            return "§c收集装置没有配置输出槽。";
        }
        ItemStack leftover = satMenu.pushItem(loot, outSlots);
        if (leftover != null && leftover.getAmount() > 0) {
            return "§c收集装置已满，本次产物作废。";
        }

        // 记账：采走一个（写进区块级账本，探测器/开凿者下次打开就能看到减少）
        ProbeIndex.addMined(world, cx, cz, resourceId, 1);
        return "§a开采成功：§f" + res.name() + " §7(剩余 §e" + (remain - 1) + "§7) §8· §e40 糖力已耗尽";
    }

    // ==================================================================
    // 进度条
    // ==================================================================

    /** 上次渲染的 stress 值：数值没变就不重写文本（连点时的主要开销）。 */
    private static final Map<String, Integer> BAR_VALUE = new java.util.concurrent.ConcurrentHashMap<>();
    /** 上次 teleport 的位置：位置几乎不变，只在首次对齐时传送一次。 */
    private static final Map<String, Location> BAR_POS = new java.util.concurrent.ConcurrentHashMap<>();

    /** 在钟上方更新进度条（10 格填充，每格 4 sN）。 */
    private static void updateBar(Block core, int stress) {
        String key = key(core);

        // 文本没变就什么都不做 —— 连点拉杆时 99% 的调用都会走这条短路
        Integer last = BAR_VALUE.get(key);
        if (last != null && last == stress) {
            TextDisplay exist = BARS.get(key);
            if (exist != null && exist.isValid()) return;
        }

        Location barLoc = barLocation(core, coreOf(core));
        if (barLoc == null) return;

        TextDisplay td = BARS.get(key);
        if (td == null || !td.isValid()) {
            td = core.getWorld().spawn(barLoc, TextDisplay.class, e -> {
                e.setBillboard(Display.Billboard.CENTER);
                e.setShadowed(true);
                e.setSeeThrough(false);
                e.setViewRange(1.0f);
                e.setPersistent(false);
            });
            BARS.put(key, td);
            BAR_POS.put(key, barLoc.clone());
        } else {
            Location prev = BAR_POS.get(key);
            if (prev == null || !prev.equals(barLoc)) {
                td.teleport(barLoc);
                BAR_POS.put(key, barLoc.clone());
            }
        }
        td.text(barText(stress));
        BAR_VALUE.put(key, stress);
    }

    /** 10 格进度条 + 数字。 */
    private static net.kyori.adventure.text.Component barText(int stress) {
        int filled = Math.min(10, stress * 10 / REQUIRED);
        StringBuilder sb = new StringBuilder("§e[");
        for (int i = 0; i < 10; i++) sb.append(i < filled ? "§6█" : "§7░");
        sb.append("§e] §f").append(stress).append("§7/§f").append(REQUIRED).append(" §e糖力");
        return net.kyori.adventure.text.Component.text(
                ChatColor.translateAlternateColorCodes('&', sb.toString()));
    }

    private static void clearBar(Block core) {
        String k = key(core);
        TextDisplay td = BARS.remove(k);
        if (td != null && td.isValid()) td.remove();
        BAR_VALUE.remove(k);
        BAR_POS.remove(k);
    }

    /** 进度条位置：应力装置的钟正上方 1.3 格。 */
    private static Location barLocation(Block core, SuperMbCore coreItem) {
        Location bell = slotLocation(core, coreItem, "stress");
        Location base = (bell != null ? bell : core.getLocation());
        return base.clone().add(0.5, 1.3, 0.5);
    }

    // ==================================================================
    // 结构定位
    // ==================================================================

    /** 从拉杆反推开凿者核心：附近找 TR_KZZ 方块。 */
    private static Block findCore(Block lever) {
        World world = lever.getWorld();
        if (world == null) return null;
        int lx = lever.getX(), ly = lever.getY(), lz = lever.getZ();
        for (int dx = -8; dx <= 8; dx++) {
            for (int dy = -6; dy <= 6; dy++) {
                for (int dz = -4; dz <= 4; dz++) {
                    Block b = world.getBlockAt(lx + dx, ly + dy, lz + dz);
                    try {
                        String id = BlockStorage.checkID(b);
                        if (id != null && "TR_KZZ".equalsIgnoreCase(id)) return b;
                    } catch (Throwable ignored) {
                        // 继续
                    }
                }
            }
        }
        return null;
    }

    /** 收集装置：satellite_slots 里 collector 指向的雕纹书架。 */
    private static Block findChest(Block core, SuperMbCore coreItem) {
        Location loc = slotLocation(core, coreItem, "collector");
        if (loc == null || loc.getWorld() == null) return null;
        return loc.getBlock();
    }

    /** 按 satellite_slots 的槽位名解析出世界坐标（朝向感知）。 */
    private static Location slotLocation(Block core, SuperMbCore coreItem, String slotName) {
        if (coreItem == null || core == null) return null;
        var slot = coreItem.getSlots().get(slotName);
        if (slot == null) return null;
        return slot.resolve(core.getLocation(), SuperStructure.dirOf(core.getLocation()));
    }

    /**
     * 收集装置还剩不剩空位。
     *
     * <p>只要 54 个输出槽里还有<b>任意一个空槽</b>就算还能装。全部占满时返回 false，
     * 拉杆会被拒绝 —— 否则玩家拉到 40 sN 才发现产物塞不进，白费力气。</p>
     *
     * <p>不精确判断"能不能堆叠"，因为产物种类事先未知；空槽是最稳妥的判据。</p>
     */
    private static boolean hasRoomForLoot(Block core, SuperMbCore coreItem) {
        Block collector = findChest(core, coreItem);
        if (collector == null) return false;

        BlockMenu menu = BlockStorage.getInventory(collector);
        if (menu == null) return false;

        SlimefunItem sf = BlockStorage.check(collector);
        if (!(sf instanceof com.tangran.tangrantech.machines.supermb.SuperMbSatellite sat)) {
            return false;
        }
        int[] slots = sat.getOutputSlots();
        if (slots.length == 0) return false;

        for (int slot : slots) {
            ItemStack item = menu.getItemInSlot(slot);
            if (item == null || item.getType().isAir()) return true;
        }
        return false;
    }

    private static SuperMbCore coreOf(Block core) {
        try {
            SlimefunItem sf = BlockStorage.check(core);
            if (sf instanceof SuperMbCore c) return c;
        } catch (Throwable ignored) {
            // 不是核心
        }
        return null;
    }

    // ==================================================================
    // 结构检查缓存
    // ==================================================================

    /** 结构检查结果缓存时长：0.5 秒内复用，避免连点反复全量扫描。 */
    private static final long STRUCT_CACHE_MS = 500L;
    private static final Map<String, StructState> STRUCT_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /** @param missing 缺哪一台（null = 全齐）；@param hasRoom 收集装置还剩空位 */
    private record StructState(String missing, boolean hasRoom, long at) {}

    private static StructState structState(Block core, SuperMbCore coreItem) {
        String k = key(core);
        long now = System.currentTimeMillis();
        StructState cached = STRUCT_CACHE.get(k);
        if (cached != null && now - cached.at() < STRUCT_CACHE_MS) return cached;

        String missing = missingStructure(core, coreItem);
        boolean room = missing == null && hasRoomForLoot(core, coreItem);
        StructState fresh = new StructState(missing, room, now);
        STRUCT_CACHE.put(k, fresh);
        if (STRUCT_CACHE.size() > 256) STRUCT_CACHE.clear();   // 防御性清理
        return fresh;
    }

    /** 结构变动后主动失效（例如玩家拆方块时调用）。 */
    public static void invalidateStructure(Block core) {
        if (core != null) STRUCT_CACHE.remove(key(core));
    }

    /**
     * 校验「主体 + 应力装置 + 收集装置」三台结构是否都成形。
     *
     * <p>早期实现只看收集箱存不存在 —— 于是钟可以不放、卫星结构可以残缺，
     * 拉杆照样能拉。现在每台机器都用它<b>自己的</b> structure 判定：</p>
     * <ul>
     *   <li>主体：{@link SuperMbCore#checkStructureOnly}</li>
     *   <li>应力装置 / 收集装置：各自的 {@link SuperMbSatellite#getStructureModel} +
     *       {@code isFormed}（钟/书架是它们自己的 core，缺了就判定失败）</li>
     * </ul>
     *
     * @return 缺哪一台；全部成形返回 null
     */
    private static String missingStructure(Block core, SuperMbCore coreItem) {
        // 主体
        if (!coreItem.checkStructureOnly(core)) return "主体";

        // 应力装置（core = 钟）
        Location stressLoc = slotLocation(core, coreItem, "stress");
        if (stressLoc == null || stressLoc.getWorld() == null) return "缺少应力装置";
        if (!satelliteFormed(stressLoc)) return "应力装置";

        // 收集装置（core = 雕纹书架）
        Location collectorLoc = slotLocation(core, coreItem, "collector");
        if (collectorLoc == null || collectorLoc.getWorld() == null) return "缺少收集装置";
        if (!satelliteFormed(collectorLoc)) return "收集装置";

        return null;
    }

    /** 某台卫星自身的结构是否成形。 */
    private static boolean satelliteFormed(Location loc) {
        try {
            Block block = loc.getBlock();
            SlimefunItem sf = BlockStorage.check(block);
            if (!(sf instanceof com.tangran.tangrantech.machines.supermb.SuperMbSatellite sat)) {
                return false;
            }
            return sat.isFormed(block);
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ==================================================================
    // 选择状态（供界面写入）
    // ==================================================================

    /** 记录玩家选中的探测器与资源（写进核心方块，持久保存）。 */
    public static void select(Block core, Location probe, String resourceId) {
        write(core, DATA_PROBE, probe.getWorld().getName() + ":" + probe.getBlockX()
                + ":" + probe.getBlockY() + ":" + probe.getBlockZ());
        write(core, DATA_RESOURCE, resourceId);
        writeInt(core, DATA_STRESS, 0);
        clearBar(core);
    }

    public static String selectedResource(Block core) {
        return read(core, DATA_RESOURCE, null);
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private static String key(Block core) {
        return core.getWorld().getName() + ":" + core.getX() + ":" + core.getY() + ":" + core.getZ();
    }

    private static Location parseLoc(String raw) {
        String[] p = raw.split(":");
        if (p.length != 4) return null;
        World w = Bukkit.getWorld(p[0]);
        if (w == null) return null;
        try {
            return new Location(w, Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String read(Block block, String key, String def) {
        try {
            String raw = BlockStorage.getLocationInfo(block.getLocation(), key);
            return raw == null ? def : raw;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static void write(Block block, String key, String value) {
        try {
            BlockStorage.addBlockInfo(block, key, value);
        } catch (Throwable ignored) {
            // 下次重试
        }
    }

    private static int readInt(Block block, String key, int def) {
        String raw = read(block, key, null);
        if (raw == null) return def;
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static void writeInt(Block block, String key, int value) {
        write(block, key, String.valueOf(value));
    }

    private static void tell(Player player, String msg) {
        player.sendMessage("§8[§8开凿者§8] " + ChatColor.translateAlternateColorCodes('&', msg));
    }

    /** 结构被拆时清理进度条实体。 */
    public static void cleanup(Block core) {
        clearBar(core);
    }

    /**
     * 清理某个位置附近所有开凿者的进度条。
     *
     * <p>卫星（钟/书架）被拆或散架时，主体那边不知道 —— 用这个方法把半径内的
     * 进度条一并收掉，避免「机器坏了进度条还飘在钟上」。</p>
     */
    public static void cleanupNear(Location center, int radius) {
        if (center == null || center.getWorld() == null) return;
        String world = center.getWorld().getName();
        int r2 = radius * radius;
        for (String k : new ArrayList<>(BARS.keySet())) {
            String[] parts = k.split(":");
            if (parts.length != 4 || !parts[0].equals(world)) continue;
            try {
                int x = Integer.parseInt(parts[1]);
                int y = Integer.parseInt(parts[2]);
                int z = Integer.parseInt(parts[3]);
                int dx = x - center.getBlockX();
                int dy = y - center.getBlockY();
                int dz = z - center.getBlockZ();
                if (dx * dx + dy * dy + dz * dz <= r2) {
                    TextDisplay td = BARS.remove(k);
                    if (td != null && td.isValid()) td.remove();
                }
            } catch (NumberFormatException ignored) {
                // 键格式不对，跳过
            }
        }
    }
}
