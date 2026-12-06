package com.tangran.tangrantech.machines.supermb;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.superblock.SuperStructure;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.util.Transformation;
import org.joml.Vector3f;

/**
 * 「大型合成结构」放置后的<b>摆放指引投影</b>。
 *
 * <h2>为什么需要</h2>
 * <p>{@code super_multi_block_machines} 那套有完整的缺块提示与分层投影；本 content 之前
 * 什么都没做，玩家放下核心方块后<b>完全不知道该在哪儿补什么方块</b> —— 只能靠 yml 手对坐标。</p>
 *
 * <p>这里做的是最直接的一件事：结构没成形时，把<b>每一格该放的方块</b>用半透明的
 * {@link BlockDisplay} 画在原位置上，摆对了那格自然被真方块挡住、摆错了一眼就能看出来。</p>
 *
 * <h2>开销控制</h2>
 * <ul>
 *   <li>只在「结构未成形」时才生成，成形立刻全部撤掉；</li>
 *   <li>每个核心最多 {@value #MAX_CELLS} 格投影，超出就不画（防止畸形 yml 刷实体）；</li>
 *   <li>每 {@value #REFRESH_MS} 毫秒才重建一次，且只在附近有玩家时才画；</li>
 *   <li>删除方块 / 插件卸载时清空（{@link #cleanup}）。</li>
 * </ul>
 */
public final class SmbPreview {

    /** 单个核心最多画多少格投影。 */
    private static final int MAX_CELLS = 64;

    /** 重建间隔（毫秒）。 */
    private static final long REFRESH_MS = 1500L;

    /** 玩家要在多近才值得画。 */
    private static final double VIEW_RANGE = 24.0;

    /** 核心位置 key → 投影实体列表。 */
    private static final Map<String, List<BlockDisplay>> SHOWN = new ConcurrentHashMap<>();

    /** 核心位置 key → 上次重建时间。 */
    private static final Map<String, Long> LAST = new ConcurrentHashMap<>();

    private SmbPreview() {}

    /**
     * 未成形时调用：把缺失的格子用半透明方块标出来。
     *
     * @param core  核心方块
     * @param model 结构模型（已编译）
     */
    public static void show(Block core, SuperStructure model) {
        if (core == null || model == null || model.isEmpty()) return;
        World world = core.getWorld();
        if (world == null) return;

        String key = key(core);
        long now = System.currentTimeMillis();
        Long last = LAST.get(key);
        if (last != null && now - last < REFRESH_MS) return;

        // 没玩家在附近就别画（未成形的机器可能在世界各地）
        if (world.getNearbyPlayers(core.getLocation().add(0.5, 0.5, 0.5), VIEW_RANGE).isEmpty()) {
            return;
        }
        LAST.put(key, now);

        clear(key);

        var dir = SuperStructure.dirOf(core.getLocation());
        List<BlockDisplay> spawned = new ArrayList<>();

        int drawn = 0;
        for (var cell : model.cells(dir).entrySet()) {
            if (drawn >= MAX_CELLS) break;
            var off = cell.getKey();
            var expect = cell.getValue();
            if (expect == null || expect.material() == null || expect.material().isAir()) continue;

            Location loc = new Location(world,
                    core.getX() + off.x(), core.getY() + off.y(), core.getZ() + off.z());

            // 已经摆对的格子不用画
            String id;
            try {
                id = BlockStorage.checkID(loc.getBlock());
            } catch (Throwable ignored) {
                id = null;
            }
            boolean ok = (expect.sfId() != null)
                    ? expect.sfId().equalsIgnoreCase(id)
                    : loc.getBlock().getType() == expect.material();
            if (ok) continue;

            Material mat = expect.material();
            if (mat == null || !mat.isBlock()) mat = Material.GLASS;
            Material finalMat = mat;

            try {
                BlockDisplay d = world.spawn(loc.add(0, 0, 0), BlockDisplay.class, e -> {
                    e.setBlock(finalMat.createBlockData());
                    e.setBillboard(Display.Billboard.FIXED);
                    e.setViewRange(0.6f);
                    e.setPersistent(false);
                    e.setGlowing(true);
                    // 缩到 0.98 让相邻格子之间留一道缝，能看清是一格一格
                    e.setTransformation(new Transformation(
                            new Vector3f(0.01f, 0.01f, 0.01f),
                            new org.joml.Quaternionf(),
                            new Vector3f(0.98f, 0.98f, 0.98f),
                            new org.joml.Quaternionf()));
                });
                spawned.add(d);
                drawn++;
            } catch (Throwable t) {
                TT.log("[超大型结构] 投影生成失败 " + loc + ": " + t);
                break;
            }
        }
        if (!spawned.isEmpty()) SHOWN.put(key, spawned);
    }

    /** 结构成形 / 方块被拆时撤掉投影。 */
    public static void cleanup(Block core) {
        if (core == null) return;
        String k = key(core);
        clear(k);
        LAST.remove(k);
    }

    /** 插件卸载时清空所有投影（/reload、热卸载时实体仍活着）。 */
    public static void shutdown() {
        for (String k : new ArrayList<>(SHOWN.keySet())) clear(k);
        SHOWN.clear();
        LAST.clear();
    }

    // ------------------------------------------------------------------

    private static void clear(String key) {
        List<BlockDisplay> list = SHOWN.remove(key);
        if (list == null) return;
        for (BlockDisplay d : list) {
            try {
                if (d.isValid()) d.remove();
            } catch (Throwable ignored) {
                // 已经没了
            }
        }
    }

    private static String key(Block core) {
        return core.getWorld().getName() + ":" + core.getX() + ":" + core.getY() + ":" + core.getZ();
    }
}
