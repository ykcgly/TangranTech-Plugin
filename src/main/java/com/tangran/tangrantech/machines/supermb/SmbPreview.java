package com.tangran.tangrantech.machines.supermb;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.superblock.SuperStructure;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    private static final int MAX_CELLS = 48;

    /** 重建间隔（毫秒）。 */
    private static final long REFRESH_MS = 1200L;

    /** 玩家要在多近才值得画。 */
    private static final double VIEW_RANGE = 24.0;

    /** 核心位置 key → 投影实体（方块 + 文字）。 */
    private static final Map<String, List<Entity>> SHOWN = new ConcurrentHashMap<>();

    /** 核心位置 key → 上次重建时间。 */
    private static final Map<String, Long> LAST = new ConcurrentHashMap<>();

    /** 玩家关掉投影的核心。 */
    private static final Set<String> DISABLED = ConcurrentHashMap.newKeySet();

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

        // 玩家关掉了就不画
        if (DISABLED.contains(key)) {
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
            collectMissing(model, core.getLocation(), dir, missing);
        }
        if (extras != null) {
            for (SatellitePiece piece : extras) {
                if (piece == null || piece.model() == null || piece.model().isEmpty()) continue;
                if (piece.coreLocation() == null || piece.coreLocation().getWorld() == null) continue;
                collectMissing(piece.model(), piece.coreLocation(), dir, missing);
            }
        }
        if (missing.isEmpty()) {
            clear(key);
            return;
        }

        // ── 分层：只留最低的那一层 ──
        int lowestY = Integer.MAX_VALUE;
        for (SuperStructure.Cell c : missing) {
            lowestY = Math.min(lowestY, c.location().getBlockY());
        }
        List<SuperStructure.Cell> layer = new ArrayList<>();
        for (SuperStructure.Cell c : missing) {
            if (c.location().getBlockY() == lowestY) layer.add(c);
        }
        if (layer.size() > MAX_CELLS) layer = new ArrayList<>(layer.subList(0, MAX_CELLS));

        clear(key);
        List<Entity> spawned = new ArrayList<>();

        for (SuperStructure.Cell c : layer) {
            Location loc = c.location();
            Material mat = c.wantMaterial();
            if (mat == null || !mat.isBlock()) mat = Material.GLASS;
            Material finalMat = mat;

            // 半透明方块
            try {
                // BlockDisplay 的方块模型原点就在实体坐标上（整数格角），
                // 再 +0.5 会让整块偏半格 —— 与 SuperBlocks 的投影保持一致
                BlockDisplay d = world.spawn(loc.clone(), BlockDisplay.class, e -> {
                    e.setBlock(finalMat.createBlockData());
                    e.setViewRange(0.6f);
                    e.setPersistent(false);
                    e.setTransformation(new Transformation(
                            new Vector3f(0.01f, 0.01f, 0.01f),
                            new Quaternionf(),
                            new Vector3f(0.98f, 0.98f, 0.98f),
                            new Quaternionf()));
                });
                spawned.add(d);
            } catch (Throwable t) {
                TT.log("[超大型结构] 投影方块生成失败 " + loc + ": " + t);
                break;
            }

            // 悬浮文字：告诉玩家该放什么
            try {
                String name = blockName(c);
                TextDisplay txt = world.spawn(loc.clone().add(0.5, 1.35, 0.5), TextDisplay.class, e -> {
                    e.setBillboard(Display.Billboard.CENTER);
                    e.setShadowed(true);
                    e.setSeeThrough(false);
                    e.setViewRange(0.5f);
                    e.setPersistent(false);
                    e.setAlignment(TextDisplay.TextAlignment.CENTER);
                });
                txt.text(net.kyori.adventure.text.Component.text(
                        ChatColor.translateAlternateColorCodes('&', "§e" + name)));
                spawned.add(txt);
            } catch (Throwable ignored) {
                // 文字失败不影响方块投影
            }
        }

        if (!spawned.isEmpty()) SHOWN.put(key, spawned);
    }

    /** 切换某台核心的投影开关。 */
    public static boolean toggle(Block core) {
        if (core == null) return false;
        String k = key(core);
        if (DISABLED.remove(k)) {
            LAST.remove(k);      // 立刻重建
            return true;         // 现在是「开」
        }
        DISABLED.add(k);
        clear(k);
        return false;            // 现在是「关」
    }

    /** 投影当前是否开着。 */
    public static boolean isEnabled(Block core) {
        return core != null && !DISABLED.contains(key(core));
    }

    /** 结构成形 / 方块被拆时撤掉投影。 */
    public static void cleanup(Block core) {
        if (core == null) return;
        String k = key(core);
        clear(k);
        LAST.remove(k);
        DISABLED.remove(k);
    }

    /** 插件卸载时清空所有投影。 */
    public static void shutdown() {
        for (String k : new ArrayList<>(SHOWN.keySet())) clear(k);
        SHOWN.clear();
        LAST.clear();
        DISABLED.clear();
    }

    // ==================================================================
    // 内部
    // ==================================================================

    private static void collectMissing(SuperStructure model, Location coreLoc,
                                       com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir dir,
                                       List<SuperStructure.Cell> out) {
        try {
            for (SuperStructure.Cell c : model.scanCells(coreLoc, dir)) {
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
        List<Entity> list = SHOWN.remove(key);
        if (list == null) return;
        for (Entity e : list) {
            try {
                if (e.isValid()) e.remove();
            } catch (Throwable ignored) {
                // 已经没了
            }
        }
    }

    private static String key(Block core) {
        return core.getWorld().getName() + ":" + core.getX() + ":" + core.getY() + ":" + core.getZ();
    }
}
