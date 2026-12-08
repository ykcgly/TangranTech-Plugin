package com.tangran.tangrantech.machines.supermb;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.superblock.SuperStructure;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.TextDisplay;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * 「大型合成结构」放置后的<b>摆放指引投影</b>。
 *
 * <h2>显示什么</h2>
 * <ul>
 *   <li><b>主体自己的结构 + 各台卫星的结构</b>（按 {@code satellite_slots} 的位置与朝向），
 *       玩家一眼能看出整机长什么样、卫星该摆在哪；</li>
 *   <li><b>分层</b>：只画「最低的那个还没搭完的 y 层」，摆完一层自动露出下一层 ——
 *       全画出来会糊成一团，而玩家是从下往上搭的；</li>
 *   <li><b>悬浮文字</b>：每格上方一行「该放什么方块」，省得玩家去翻 yml。</li>
 * </ul>
 *
 * <h2>开关</h2>
 * <p>{@link #toggle(Block)} 切换某台核心的投影（默认开）。Shift+右键核心即可切换，
 * 老手搭熟之后可以关掉。</p>
 *
 * <h2>开销控制</h2>
 * <p>只在未成形时生成；{@value #REFRESH_MS} 毫秒重建一次；只在 24 格内有玩家时才画；
 * 单次最多 {@value #MAX_CELLS} 格；成形 / 拆除 / 卸载立刻清空。</p>
 */
public final class SmbPreview {

    /** 单次最多画多少格。 */
    /**
     * 单次最多画多少格。
     *
     * <p>开凿者主体 6×6×3 有效格约 100 格上下（含卫星更多），
     * 48 会把整层截断成半截 —— 这也是投影看着「缺一块」的原因之一。
     * 提到 128，实测 128 格 ×2 实体（方块+文字）仍在可接受范围。</p>
     */
    private static final int MAX_CELLS = 128;

    /** 两次扫描的最小间隔（毫秒）。增量更新不会闪烁，这个只防高频重扫。 */
    private static final long REFRESH_MS = 400L;

    /** 玩家要在多近才值得画。 */
    private static final double VIEW_RANGE = 24.0;

    /**
     * 核心位置 key → （格子坐标 → 该格的实体）。
     *
     * <p>按格记录是为了<b>增量更新</b>：摆对一格只删那一格，其余实体原地不动，
     * 不会整批重建导致闪烁（早期实现是 clear + 全量重建，视觉上一直在闪）。</p>
     */
    private static final Map<String, Map<Location, List<Entity>>> SHOWN = new ConcurrentHashMap<>();

    /** 核心位置 key → 上次重建时间。 */
    private static final Map<String, Long> LAST = new ConcurrentHashMap<>();

    /** 核心位置 key → 该结构的全部 y 层（升序，运行时算出来的快照）。 */
    private static final Map<String, int[]> LAYER_YS = new ConcurrentHashMap<>();

    /** 「显示所有层」的标记值。 */
    private static final int SHOW_ALL = -1;

    // ── 持久化键（写在核心方块的 BlockData 上，重启不丢）──
    private static final String DATA_LAYER = "SMB_PREVIEW_LAYER";       // 层索引 / -1=全部
    private static final String DATA_PREVIEW_OFF = "SMB_PREVIEW_OFF";   // 1=整体投影关闭
    private static final String DATA_SAT_OFF = "SMB_PREVIEW_SAT_OFF";   // 1=卫星投影关闭

    /** 一台卫星的结构：它的核心世界坐标 + 结构模型。 */
    public record SatellitePiece(Location coreLocation, SuperStructure model) {}

    private SmbPreview() {}

    // ==================================================================
    // 对外
    // ==================================================================

    /** 只画主结构（卫星自己用）。 */
    public static void show(Block core, SuperStructure model) {
        show(core, model, List.of());
    }

    /**
     * 未成形时调用：把缺失的格子用半透明方块 + 文字标出来，附带卫星结构。
     *
     * @param extras 卫星结构（相对主体的位置由调用方算好）
     */
    public static void show(Block core, SuperStructure model, List<SatellitePiece> extras) {
        if (core == null) return;
        World world = core.getWorld();
        if (world == null) return;

        String key = key(core);

        // 玩家关掉了就不画（状态存在方块数据里，重启保留）
        if (isOff(core)) {
            clear(key);
            return;
        }

        long now = System.currentTimeMillis();
        Long last = LAST.get(key);
        if (last != null && now - last < REFRESH_MS) return;

        // 附近没人就别画（未成形的机器可能在世界各处）
        if (world.getNearbyPlayers(core.getLocation().add(0.5, 0.5, 0.5), VIEW_RANGE).isEmpty()) {
            return;
        }
        LAST.put(key, now);

        var dir = SuperStructure.dirOf(core.getLocation());

        // ── 收集所有缺失格（主结构 + 卫星）──
        List<SuperStructure.Cell> missing = new ArrayList<>();
        if (model != null && !model.isEmpty()) {
            collectMissing(model, core.getLocation(), dir, missing, true);   // 主体核心已在位
        }
        if (extras != null && !isSatOff(core)) {
            for (SatellitePiece piece : extras) {
                if (piece == null || piece.model() == null || piece.model().isEmpty()) continue;
                if (piece.coreLocation() == null || piece.coreLocation().getWorld() == null) continue;
                // 卫星的**位置**（piece.coreLocation）已经由主体 dir 旋转 offset 算好了，
                // 但卫星**自身的结构**必须用它自己的朝向展开 ——
                // 卫星核心有自己的 TTHorizonDirection（放置时继承主体，通常一致，
                // 但不该混用主体的 dir：一旦继承没成功或日后单独调过朝向，
                // 拿主体的 dir 去画卫星会整体多转一个角度）。
                var satDir = SuperMbRegistry.effectiveDir(piece.coreLocation());
                collectMissing(piece.model(), piece.coreLocation(), satDir, missing, false);   // 卫星核心要画
            }
        }
        if (missing.isEmpty()) {
            clear(key);
            return;
        }

        // ── 分层：记录全部 y，再按当前层模式过滤 ──
        int[] ys = missing.stream()
                .mapToInt(c -> c.location().getBlockY())
                .distinct().sorted().toArray();
        if (ys.length > 0) LAYER_YS.put(key, ys);

        int state = layerOf(core);
        int showY;
        if (state == Integer.MIN_VALUE || state == SHOW_ALL) {
            // 默认显示**全部**未完成格。
            // 之前默认只画最低一层，玩家一眼看过去就是「投影缺一半」——
            // 结构有好几层时根本判断不出整体形状。想逐层看就右键切层。
            showY = Integer.MIN_VALUE;
        } else {
            showY = (state >= 0 && state < ys.length) ? ys[state] : ys[0];
        }

        List<SuperStructure.Cell> layer = new ArrayList<>();
        for (SuperStructure.Cell c : missing) {
            if (showY == Integer.MIN_VALUE || c.location().getBlockY() == showY) layer.add(c);
        }
        if (layer.size() > MAX_CELLS) layer = new ArrayList<>(layer.subList(0, MAX_CELLS));

        // ── 增量更新：只增删差异格子，其余实体原地不动 ──
        Map<Location, List<Entity>> current = SHOWN.computeIfAbsent(key, k -> new java.util.concurrent.ConcurrentHashMap<>());

        java.util.Set<Location> targets = new java.util.HashSet<>();
        for (SuperStructure.Cell c : layer) targets.add(c.location());

        // 1) 删掉已经不需要的格子（摆对了 / 换层了）
        for (Location loc : new ArrayList<>(current.keySet())) {
            if (targets.contains(loc)) continue;
            List<Entity> old = current.remove(loc);
            if (old != null) for (Entity e : old) removeQuietly(e);
        }

        // 2) 为新增的格子生成实体（已存在的跳过 → 不闪烁）
        for (SuperStructure.Cell c : layer) {
            Location loc = c.location();
            if (current.containsKey(loc)) continue;

            Material mat = c.wantMaterial();
            if (mat == null || !mat.isBlock()) mat = Material.GLASS;
            Material finalMat = mat;

            // 投影用「期望方块的完整状态」渲染：
            // 上半砖 / 下半砖、楼梯朝向、漏斗方向在投影里都能一眼看出来，
            // 玩家不用去读悬浮文字就知道该放成什么样
            org.bukkit.block.data.BlockData previewData;
            try {
                // Cell 里的 wantBlockData 已按当前朝向旋转好，直接用
                String wantData = c.wantBlockData();
                if (wantData != null && !wantData.isBlank()) {
                    previewData = org.bukkit.Bukkit.createBlockData(wantData);
                } else {
                    previewData = finalMat.createBlockData();
                }
            } catch (Throwable t) {
                previewData = finalMat.createBlockData();
            }
            org.bukkit.block.data.BlockData finalData = previewData;
            List<Entity> group = new ArrayList<>(2);

            // 半透明方块（BlockDisplay 原点就在实体坐标上，不能再 +0.5）
            try {
                BlockDisplay d = world.spawn(loc.clone(), BlockDisplay.class, e -> {
                    e.setBlock(finalData);
                    e.setViewRange(0.6f);
                    e.setPersistent(false);
                    e.setTransformation(new Transformation(
                            new Vector3f(0.01f, 0.01f, 0.01f),
                            new Quaternionf(),
                            new Vector3f(0.98f, 0.98f, 0.98f),
                            new Quaternionf()));
                });
                group.add(d);
            } catch (Throwable t) {
                TT.log("[超大型结构] 投影方块生成失败 " + loc + ": " + t);
                continue;
            }

            // 悬浮文字
            try {
                TextDisplay txt = world.spawn(loc.clone().add(0.5, 1.35, 0.5), TextDisplay.class, e -> {
                    e.setBillboard(Display.Billboard.CENTER);
                    e.setShadowed(true);
                    e.setSeeThrough(false);
                    e.setViewRange(0.5f);
                    e.setPersistent(false);
                    e.setAlignment(TextDisplay.TextAlignment.CENTER);
                });
                txt.text(net.kyori.adventure.text.Component.text(
                        ChatColor.translateAlternateColorCodes('&', "§e" + blockName(c))));
                group.add(txt);
            } catch (Throwable ignored) {
                // 文字失败不影响方块投影
            }

            current.put(loc, group);
        }

        if (current.isEmpty()) SHOWN.remove(key);
    }

    private static void removeQuietly(Entity e) {
        try {
            if (e.isValid()) e.remove();
        } catch (Throwable ignored) {
            // 已经没了
        }
    }

    /**
     * 切换投影层（对齐 {@code SuperBlocks.switchLayer}：单层 ↔ 全部层循环）。
     *
     * <p>循环顺序：自动/全部 → 第 1 层（y 最小）→ 第 2 层 → … → 回到全部。
     * {@code down = true}（潜行右键）反向走。</p>
     *
     * @return 给玩家的提示；层数 ≤ 1 时返回 null
     */
    public static String cycleLayer(Block core) {
        if (core == null) return null;
        String k = key(core);
        int[] ys = LAYER_YS.get(k);
        if (ys == null || ys.length <= 1) return null;

        int cur = layerOf(core);
        int idx;
        if (cur == Integer.MIN_VALUE || cur == SHOW_ALL) {
            idx = 0;                                               // 自动/全部 → 第 1 层
        } else if (cur >= ys.length - 1) {
            idx = SHOW_ALL;                                        // 最后一层 → 全部
        } else {
            idx = cur + 1;
        }

        setLayer(core, idx);
        LAST.remove(k);                                            // 立刻重建
        return idx == SHOW_ALL
                ? "§a已切换显示层为§f所有层"
                : "§a已切换显示层为 §fy=" + ys[idx] + " §7(第 " + (idx + 1) + "/" + ys.length + " 层)";
    }

    // ---------- 持久化读写 ----------

    private static int layerOf(Block core) {
        String raw = read(core, DATA_LAYER);
        if (raw == null) return Integer.MIN_VALUE;                 // 未设置 = 自动
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ignored) {
            return Integer.MIN_VALUE;
        }
    }

    private static void setLayer(Block core, int idx) {
        write(core, DATA_LAYER, String.valueOf(idx));
    }

    /** 整体投影是否被玩家关掉。 */
    public static boolean isOff(Block core) {
        return "1".equals(read(core, DATA_PREVIEW_OFF));
    }

    /** 卫星投影是否被玩家单独关掉。 */
    public static boolean isSatOff(Block core) {
        return "1".equals(read(core, DATA_SAT_OFF));
    }

    private static String read(Block core, String key) {
        try {
            return BlockStorage.getLocationInfo(core.getLocation(), key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void write(Block core, String key, String value) {
        try {
            BlockStorage.addBlockInfo(core, key, value);
        } catch (Throwable ignored) {
            // 下次重试
        }
    }

    /** 切换某台核心的投影开关。 */
    public static boolean toggle(Block core) {
        if (core == null) return false;
        boolean nowOff = !isOff(core);
        write(core, DATA_PREVIEW_OFF, nowOff ? "1" : "0");
        if (nowOff) clear(key(core));
        else LAST.remove(key(core));           // 立刻重建
        return !nowOff;                        // true = 现在是「开」
    }

    /** 只切换卫星部分的投影。 */
    public static boolean toggleSatellites(Block core) {
        if (core == null) return false;
        boolean nowOff = !isSatOff(core);
        write(core, DATA_SAT_OFF, nowOff ? "1" : "0");
        LAST.remove(key(core));                // 立刻重建（只影响卫星片段）
        return !nowOff;
    }

    /** 整体投影当前是否开着。 */
    public static boolean isEnabled(Block core) {
        return core != null && !isOff(core);
    }

    /** 结构成形 / 方块被拆时撤掉投影。 */
    public static void cleanup(Block core) {
        if (core == null) return;
        String k = key(core);
        clear(k);
        LAST.remove(k);
        LAYER_YS.remove(k);
        // 持久化状态（SMB_PREVIEW_*）随方块一起被 BlockStorage 清掉，无需手动删
    }

    /** 插件卸载时清空所有投影。 */
    public static void shutdown() {
        for (String k : new ArrayList<>(SHOWN.keySet())) clear(k);
        SHOWN.clear();
        LAST.clear();
        LAYER_YS.clear();
    }

    // ==================================================================
    // 内部
    // ==================================================================

    /**
     * 收集缺失格。
     *
     * @param skipCore 是否跳过「核心格」。
     *                 <p>主体传 true：主体核心就是玩家脚下那台，已在位，画了反而挡视线。
     *                 卫星传 false：卫星核心（钟 / 雕纹书架）还没放的时候，
     *                 <b>必须</b>把它的位置也投影出来，否则玩家不知道卫星该放哪 ——
     *                 之前一刀切跳过 core，导致卫星核心的投影整个消失了。</p>
     */
    private static void collectMissing(SuperStructure model, Location coreLoc,
                                       com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir dir,
                                       List<SuperStructure.Cell> out,
                                       boolean skipCore) {
        try {
            for (SuperStructure.Cell c : model.scanCells(coreLoc, dir)) {
                if (skipCore && c.core()) continue;
                if (!c.ok()) out.add(c);
            }
        } catch (Throwable t) {
            TT.log("[超大型结构] 投影扫描失败 " + coreLoc + ": " + t);
        }
    }

    /** 该格该放什么方块（中文名优先）。 */
    private static String blockName(SuperStructure.Cell c) {
        String id = c.expectSfId();
        if (id != null && !id.isBlank()) {
            try {
                var sf = io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem
                        .getById(id.toUpperCase(java.util.Locale.ROOT));
                if (sf != null && sf.getItem() != null && sf.getItem().hasItemMeta()
                        && sf.getItem().getItemMeta() != null
                        && sf.getItem().getItemMeta().hasDisplayName()) {
                    return ChatColor.stripColor(sf.getItem().getItemMeta().getDisplayName());
                }
            } catch (Throwable ignored) {
                // 退到 id
            }
            return id;
        }
        Material m = c.wantMaterial();
        if (m == null) return "?";
        try {
            String zh = com.tangran.tangrantech.util.ZhNames.of(m);
            if (zh != null && !zh.isBlank()) return zh;
        } catch (Throwable ignored) {
            // 退到材质名
        }
        return m.name();
    }

    private static void clear(String key) {
        Map<Location, List<Entity>> map = SHOWN.remove(key);
        if (map == null) return;
        for (List<Entity> list : map.values()) {
            for (Entity e : list) removeQuietly(e);
        }
    }

    private static String key(Block core) {
        return core.getWorld().getName() + ":" + core.getX() + ":" + core.getY() + ":" + core.getZ();
    }
}
