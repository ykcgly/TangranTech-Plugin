package com.tangran.tangrantech.native_scripts.daofa;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.TTSuperMultiBlockMachine;
import com.tangran.tangrantech.machines.superblock.SuperStructure;
import com.tangran.tangrantech.machines.supermb.SuperMbCore;
import com.tangran.tangrantech.machines.supermb.SuperMbSatellite;
import com.tangran.tangrantech.native_scripts.NativeLifecycleScript;
import com.tangran.tangrantech.util.ZhNames;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

/**
 * 「道法/大型结构填充」的原生实现（对应 {@code scripts/道法/大型结构填充.js}）。
 * 「纳界袋」{@code TR_DXJGTCB}：右键超多方块机器的核心，自动把缺失的部件补齐。
 *
 * <p>流程：扫描结构 → 统计缺失 → 建筑权限检查 → （生存模式）校验并收取材料 → 摆方块 → 写粘液数据
 * → 复查并如实回执。</p>
 *
 * <p>生存模式「缺什么收什么」，创造模式一键填充（不检测背包、不消耗材料）。</p>
 *
 * <p><b>与原脚本的四条硬性一致（都是踩过坑的）</b>：</p>
 * <ol>
 *   <li><b>先摆实体方块，再写粘液数据</b>。原脚本用 javap 实证过 RSC 的
 *       {@code buildMultiBlock} 对粘液部件<b>只写数据、从不 setType</b>，
 *       于是产生「机器能成型、也能工作，但方块是空气」的幽灵结构。
 *       本插件的 {@link TTSuperMultiBlockMachine} 没有这个问题（结构比对本身就是看实体方块），
 *       但补齐顺序仍然必须是 {@code setType} → {@code BlockStorage.store}：
 *       方块实体材质要先摆上方块，写 PDC 才写得进 TileState。</li>
 *   <li><b>权限检查只对「没有粘液数据」的位置发 {@link BlockBreakEvent}</b>。
 *       Slimefun 的 {@code isEventFaked} 只认 mcMMO / QuickShops 的假事件，
 *       我们自己合成的破坏事件会被当成真破坏处理 → 掉出机器物品并把方块数据标记删除，
 *       等于把机器拆了。因此 {@link #pickPermissionProbe} 在目标位置有粘液数据时，
 *       会换成它上下左右里第一个没有粘液数据的位置（领地/保护区是整片区域判定，
 *       相邻一格的结论一样；探针是空气时事件对粘液完全无副作用）。
 *       找不到安全探针就跳过检查——宁可放行，也不能冒着拆掉机器的风险。</li>
 *   <li><b>只要部件不符就要收材料，绝不免费补</b>。免费补一个粘液方块 = 玩家挖掉即可拿到物品
 *       ⇒ 刷物口子（原脚本注释记录过玩家实测反馈）。</li>
 *   <li><b>复查后如实回执</b>：补完再扫一次，仍有部件没成型就直说，不谎报「搭建完成」。</li>
 * </ol>
 *
 * <p>与原脚本的差异：原脚本通过 RSC 的 {@code SuperMultiBlockManager.getCoreStorage().get(loc)}
 * 与部件类的 protected 字段（{@code target} / {@code blockData}）拿结构信息，本插件改为直接读
 * {@link TTSuperMultiBlockMachine#scanCells(Block)} 的快照——同一套坐标公式与比对规则，
 * 但不需要任何反射。原脚本那段「GraalJS 读 protected 字段不抛异常只给 undefined、
 * 导致 try/catch 兜底永远走不到」的坑在 Java 里不存在。</p>
 */
public final class LargeStructureFillScript implements NativeLifecycleScript {

    /** 自定义十六进制颜色占位。 */
    private static final String PREFIX = "§7[填充] ";

    /** 粘液材料 key 前缀。 */
    private static final String KEY_SF = "sf:";
    /** 原版材料 key 前缀。 */
    private static final String KEY_MC = "mc:";

    @Override
    public Object invoke(String fn, Object... args) {
        if (!"onUse".equals(fn)) return null;
        if (args.length == 0 || !(args[0] instanceof PlayerInteractEvent event)) {
            return Boolean.FALSE;
        }
        try {
            if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return Boolean.FALSE;
            Block block = event.getClickedBlock();
            if (block == null) return Boolean.FALSE;

            Player player = event.getPlayer();
            SlimefunItem sf = BlockStorage.check(block);
            // ① 糖然科技自己的超多方块
            if (sf instanceof TTSuperMultiBlockMachine machine) {
                // 确认要处理才取消：填充棒对着别的东西右键不该被拦（blaze_rod 本身没有原版行为，
                // 但结构与填充是「消耗背包材料」的重操作，取消掉同 tick 的其它交互语义更干净）
                try {
                    event.setCancelled(true);
                } catch (Throwable ignored) {
                    // 事件不可取消时忽略
                }
                fill(player, machine, block);
                return Boolean.TRUE;
            }

            // ② 糖然科技的大型合成结构（super_mb_machine）：核心与卫星都支持
            if (sf instanceof SuperMbCore smbCore) {
                try { event.setCancelled(true); } catch (Throwable ignored) { }
                fillSmb(player, smbCore.getStructureModel(), block);
                return Boolean.TRUE;
            }
            if (sf instanceof SuperMbSatellite smbSat) {
                try { event.setCancelled(true); } catch (Throwable ignored) { }
                fillSmb(player, smbSat.getStructureModel(), block);
                return Boolean.TRUE;
            }

            // ③ RSC 系超多方块（星眠 / 口木 / HippoTech / 冷殇 …）——全反射适配，
            //    糖然科技不 import 任何 RSC 类，没装 RSC 的服上静默跳过
            Object smb = rscSuperMultiBlock(block);
            if (smb == null) return Boolean.FALSE;
            try {
                event.setCancelled(true);
            } catch (Throwable ignored) {
                // 事件不可取消时忽略
            }
            fillRsc(player, smb);
            return Boolean.TRUE;
        } catch (Throwable t) {
            TT.log("大型结构填充处理出错: " + t);
            try {
                if (args[0] instanceof PlayerInteractEvent e) {
                    e.getPlayer().sendMessage("§c填充失败: " + t);
                }
            } catch (Throwable ignored) {
                // 忽略
            }
            return Boolean.FALSE;
        }
    }

    // ==================================================================
    // 大型合成结构（super_mb_machine）
    // ==================================================================

    /**
     * 填充一台「大型合成结构」（核心或卫星）。
     *
     * <p>与超多方块那套共用同一套判定规则（{@link SuperStructure}），区别只在
     * Cell 的类型：这里用 {@code SuperStructure.Cell(location, wantMaterial, expectSfId, ok)}。</p>
     *
     * <p>放置顺序与超多方块一致：<b>先 {@code setType} 摆方块，再 {@code BlockStorage.store}
     * 写粘液数据</b>。反过来写 PDC 时方块还不存在，数据会丢。</p>
     */
    private static void fillSmb(Player player, SuperStructure model, Block core) {
        if (model == null || model.isEmpty()) {
            player.sendMessage(PREFIX + "这台结构没有配置 structure 段，无法填充");
            return;
        }

        // 两个值要分清：
        //   actual —— 机器实际朝向，交给 scanCells（它内部会减 baseDir 换成旋转步数）
        //   eff    —— 已经换算好的旋转步数，交给 placeSmbCell
        //             （rotateBlockDataFor 不会自己减 baseDir，传 actual 会多转）
        var actual = com.tangran.tangrantech.machines.supermb.SuperMbRegistry.effectiveDir(core.getLocation());
        var eff = model.effective(actual);
        List<SuperStructure.Cell> cells = model.scanCells(core.getLocation(), actual);

        List<SuperStructure.Cell> missing = new ArrayList<>();
        for (SuperStructure.Cell c : cells) {
            if (!c.ok()) missing.add(c);
        }

        if (missing.isEmpty()) {
            player.sendMessage(PREFIX + "这台结构已经是完整的，无需填充");
            return;
        }

        // 统计材料需求 + 展示名
        Map<String, Integer> needed = new LinkedHashMap<>();
        Map<String, String> display = new LinkedHashMap<>();
        for (SuperStructure.Cell c : missing) {
            String key = smbKeyOf(c);
            needed.merge(key, 1, Integer::sum);
            display.putIfAbsent(key, smbDisplayName(c));
        }

        // 权限检查放在收材料之前：没权限就一点都不该动
        for (SuperStructure.Cell c : missing) {
            Location probeLoc = pickPermissionProbe(c.location());
            if (probeLoc == null) continue;
            if (hasBuildPermission(player, probeLoc.getBlock())) continue;
            player.sendMessage("§c" + PREFIX + "你没有权限修改这里的方块！");
            return;
        }

        boolean creative = false;
        try {
            creative = player.getGameMode() == GameMode.CREATIVE;
        } catch (Throwable ignored) {
            // 取不到模式按生存处理
        }

        if (!creative) {
            List<String> miss = new ArrayList<>();
            for (Map.Entry<String, Integer> e : needed.entrySet()) {
                int have = countNeed(player, e.getKey());
                if (have < e.getValue()) {
                    miss.add(display.getOrDefault(e.getKey(), e.getKey())
                            + " x" + (e.getValue() - have));
                }
            }
            if (!miss.isEmpty()) {
                player.sendMessage(PREFIX + "§c材料不足，还缺：");
                for (String m : miss) player.sendMessage("§7  - " + m);
                return;
            }
            // 扣材料
            for (Map.Entry<String, Integer> e : needed.entrySet()) {
                takeNeed(player, e.getKey(), e.getValue());
            }
        }

        int placed = 0;
        for (SuperStructure.Cell c : missing) {
            if (placeSmbCell(c, eff)) placed++;
        }
        player.sendMessage(creative
                ? "§a" + PREFIX + "搭建完成（创造模式 · 一键填充）"
                : "§a" + PREFIX + "搭建完成，补齐 " + placed + " 格");
    }

    /** 缺失格的键：粘液物品按 id，原版按材质名。 */
    private static String smbKeyOf(SuperStructure.Cell c) {
        String id = c.expectSfId();
        if (id != null && !id.isBlank()) return KEY_SF + id.toLowerCase(Locale.ROOT);
        Material m = c.wantMaterial();
        return KEY_MC + (m == null ? "AIR" : m.name());
    }

    /** 缺失格的展示名。 */
    private static String smbDisplayName(SuperStructure.Cell c) {
        String id = c.expectSfId();
        if (id != null && !id.isBlank()) {
            try {
                SlimefunItem sf = SlimefunItem.getById(id.toUpperCase(Locale.ROOT));
                if (sf != null && sf.getItem() != null && sf.getItem().hasItemMeta()
                        && sf.getItem().getItemMeta() != null
                        && sf.getItem().getItemMeta().hasDisplayName()) {
                    return sf.getItem().getItemMeta().getDisplayName();
                }
            } catch (Throwable ignored) {
                // 退到 id
            }
            return id;
        }
        Material m = c.wantMaterial();
        if (m == null) return "未知方块";
        try {
            String zh = ZhNames.of(m);
            if (zh != null && !zh.isBlank()) return zh;
        } catch (Throwable ignored) {
            // 退到材质名
        }
        return m.name();
    }

    /** 摆一格：先 setType，再写粘液数据。 */
    /**
     * 摆一格。
     *
     * <p>{@code dir} 参数已不再用于旋转方块状态 —— {@link SuperStructure.Cell#wantBlockData()}
     * 本身就已经是「按当前朝向旋转好的最终状态」。保留参数是为了签名稳定。</p>
     */
    private static boolean placeSmbCell(SuperStructure.Cell c,
                                        com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir dir) {
        try {
            Block block = c.location().getBlock();
            Material want = c.wantMaterial();
            boolean changed = false;

            if (want != null && want.isBlock() && !c.core()) {
                // 核心格跳过：发射器/雕纹书架这类核心的朝向是玩家放置时定的，
                // yml 里的 block_data 只是导出快照，拿它覆盖会把核心转歪
                // （填充工具建结构时尤其明显）
                //
                // 优先用 yml 里记录的完整方块状态（楼梯朝向 / 漏斗方向 / 滴水石锥方向…）
                String bd = c.wantBlockData();
                if (bd != null && !bd.isBlank()) {
                    try {
                        // Cell 里的状态已经按当前朝向旋转好，直接 setBlockData
                        org.bukkit.block.data.BlockData data = Bukkit.createBlockData(bd);
                        if (block.getBlockData() != data) {
                            block.setBlockData(data, false);
                            changed = true;
                        }
                    } catch (Throwable t) {
                        TT.log("方块状态解析失败（回退为纯材质）: " + bd);
                        if (block.getType() != want) {
                            block.setType(want, false);
                            changed = true;
                        }
                    }
                } else if (block.getType() != want) {
                    block.setType(want, false);
                    changed = true;
                }
            }

            String id = c.expectSfId();
            if (id != null && !id.isBlank()) {
                String existing = null;
                try {
                    existing = BlockStorage.checkID(block);
                } catch (Throwable ignored) {
                    // 视为无数据
                }
                if (existing == null || !existing.equalsIgnoreCase(id)) {
                    BlockStorage.store(block, id.toUpperCase(Locale.ROOT));
                    changed = true;
                }
            }
            return changed;
        } catch (Throwable t) {
            TT.log("大型结构填充失败 " + c.location() + ": " + t);
            return false;
        }
    }

    /** 一次填充的完整流程。 */
    private static void fill(Player player, TTSuperMultiBlockMachine machine, Block core) {
        List<TTSuperMultiBlockMachine.Cell> cells = machine.scanCells(core);

        List<TTSuperMultiBlockMachine.Cell> missing = new ArrayList<>();
        for (TTSuperMultiBlockMachine.Cell c : cells) {
            if (!c.ok()) missing.add(c);
        }

        if (missing.isEmpty()) {
            player.sendMessage(PREFIX + "这台结构已经是完整的，无需填充");
            return;
        }

        // 统计材料需求 + 展示名
        Map<String, Integer> needed = new LinkedHashMap<>();
        Map<String, String> display = new LinkedHashMap<>();
        for (TTSuperMultiBlockMachine.Cell c : missing) {
            String key = keyOf(c);
            needed.merge(key, 1, Integer::sum);
            display.putIfAbsent(key, displayName(c));
        }

        // 权限检查：放在收材料之前——没权限就一点都不该动，也不能先把材料扣了
        for (TTSuperMultiBlockMachine.Cell c : missing) {
            Location probeLoc = pickPermissionProbe(c.block().getLocation());
            if (probeLoc == null) continue;
            Block probe = probeLoc.getBlock();
            if (hasBuildPermission(player, probe)) continue;
            player.sendMessage("§c" + PREFIX + "你没有权限修改这里的方块！");
            return;
        }

        boolean creative = false;
        try {
            creative = player.getGameMode() == GameMode.CREATIVE;
        } catch (Throwable ignored) {
            // 取不到模式按生存处理
        }

        if (!creative) {
            List<String> miss = new ArrayList<>();
            for (Map.Entry<String, Integer> e : needed.entrySet()) {
                int have = countNeed(player, e.getKey());
                if (have < e.getValue()) {
                    miss.add(display.getOrDefault(e.getKey(), e.getKey())
                            + " x" + (e.getValue() - have));
                }
            }
            if (!miss.isEmpty()) {
                player.sendMessage("§c缺少材料: " + String.join("、", miss));
                return;
            }
            for (Map.Entry<String, Integer> e : needed.entrySet()) {
                takeNeed(player, e.getKey(), e.getValue());
            }
            try {
                player.updateInventory();
            } catch (Throwable ignored) {
                // 已废弃接口
            }
        }

        // ① 先摆实体方块 + 写粘液数据（顺序不可反）
        int placed = 0;
        for (TTSuperMultiBlockMachine.Cell c : missing) {
            if (placeCell(c)) placed++;
        }

        // ② 复查，如实回执
        int left = 0;
        try {
            for (TTSuperMultiBlockMachine.Cell c : machine.scanCells(core)) {
                if (!c.ok()) left++;
            }
        } catch (Throwable ignored) {
            // 复查失败就按 0 处理，不阻断回执
        }

        if (left > 0) {
            player.sendMessage("§e" + PREFIX + "已补 " + placed + " 处方块，但还有 §c" + left
                    + " §e个部件没能成型（请联系服主查看原因）");
        } else {
            player.sendMessage(creative
                    ? "§a" + PREFIX + "搭建完成（创造模式 · 一键填充）"
                    : "§a" + PREFIX + "搭建完成");
        }
    }

    // ------------------------------------------------------------------
    // 材料 key / 展示名
    // ------------------------------------------------------------------

    /** 材料 key：粘液物品用 {@code sf:<id>}，原版方块用 {@code mc:<MATERIAL>}。 */
    private static String keyOf(TTSuperMultiBlockMachine.Cell c) {
        String id = c.expectSfId();
        if (id != null && !id.isBlank()) {
            return KEY_SF + id.toLowerCase(Locale.ROOT);
        }
        return KEY_MC + c.wantMaterial().name();
    }

    /** 缺失材料的展示名：粘液物品优先用它的显示名，原版方块用中文名。 */
    private static String displayName(TTSuperMultiBlockMachine.Cell c) {
        String id = c.expectSfId();
        if (id != null && !id.isBlank()) {
            try {
                SlimefunItem sf = SlimefunItem.getById(id.toUpperCase(Locale.ROOT));
                if (sf != null) {
                    ItemStack it = sf.getItem();
                    if (it != null && it.hasItemMeta() && it.getItemMeta() != null
                            && it.getItemMeta().hasDisplayName()) {
                        return it.getItemMeta().getDisplayName();
                    }
                }
            } catch (Throwable ignored) {
                // 退到 id
            }
            return id;
        }
        return ZhNames.orEnglish(c.wantMaterial());
    }

    // ------------------------------------------------------------------
    // 材料匹配 / 统计 / 扣除
    // ------------------------------------------------------------------

    /** 手上物品是否匹配材料 key。 */
    private static boolean matchNeed(ItemStack stack, String key) {
        if (stack == null || stack.getType().isAir()) return false;
        if (key.startsWith(KEY_MC)) {
            return stack.getType().name().equals(key.substring(KEY_MC.length()));
        }
        if (key.startsWith(KEY_SF)) {
            try {
                SlimefunItem sf = SlimefunItem.getByItem(stack);
                if (sf == null) return false;
                return String.valueOf(sf.getId())
                        .equalsIgnoreCase(key.substring(KEY_SF.length()));
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    /** 背包（含副手）里某材料的数量。 */
    private static int countNeed(Player player, String key) {
        int count = 0;
        try {
            PlayerInventory inv = player.getInventory();
            for (int i = 0; i < 36; i++) {
                ItemStack stack = inv.getItem(i);
                if (matchNeed(stack, key)) count += stack.getAmount();
            }
            ItemStack off = inv.getItem(40);
            if (matchNeed(off, key)) count += off.getAmount();
        } catch (Throwable ignored) {
            // 忽略
        }
        return count;
    }

    /** 扣除指定数量的材料；数量不足时返回 false 且不做任何扣除。 */
    private static boolean takeNeed(Player player, String key, int amount) {
        if (countNeed(player, key) < amount) return false;
        try {
            PlayerInventory inv = player.getInventory();
            int remain = amount;
            for (int i = 0; i < 36 && remain > 0; i++) {
                ItemStack stack = inv.getItem(i);
                if (!matchNeed(stack, key)) continue;
                int take = Math.min(stack.getAmount(), remain);
                int left = stack.getAmount() - take;
                if (left <= 0) {
                    inv.setItem(i, null);
                } else {
                    stack.setAmount(left);
                }
                remain -= take;
            }
            if (remain > 0) {
                ItemStack off = inv.getItem(40);
                if (matchNeed(off, key)) {
                    int take = Math.min(off.getAmount(), remain);
                    if (off.getAmount() - take <= 0) {
                        inv.setItem(40, null);
                    } else {
                        off.setAmount(off.getAmount() - take);
                    }
                    remain -= take;
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 权限
    // ------------------------------------------------------------------

    /** 这个位置「粘液认不认为是它的方块」。 */
    private static boolean hasSlimefunDataAt(Location loc) {
        try {
            return loc != null && BlockStorage.checkID(loc) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 挑一个可以安全模拟破坏的探针位置。
     *
     * <p>目标位置本身没有粘液数据 → 直接用它；有粘液数据（核心 / 幽灵部件）→ 换成它上下左右里
     * 第一个没有粘液数据的位置。找不到安全探针返回 null（调用方跳过检查）。</p>
     */
    private static Location pickPermissionProbe(Location loc) {
        try {
            if (loc == null) return null;
            if (!hasSlimefunDataAt(loc)) return loc;

            World world = loc.getWorld();
            int x = loc.getBlockX();
            int y = loc.getBlockY();
            int z = loc.getBlockZ();
            int[][] offsets = {
                    {0, 1, 0}, {0, -1, 0}, {1, 0, 0},
                    {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 2, 0}, {0, 3, 0},
            };
            for (int[] o : offsets) {
                Location probe = new Location(world, x + o[0], y + o[1], z + o[2]);
                if (!hasSlimefunDataAt(probe)) return probe;
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        return null;
    }

    /**
     * 模拟一次「破坏这个方块」，谁取消（Res 领地 / 圈地 / WorldGuard / 各种保护插件）
     * 就说明玩家没权限。检测本身异常时放行——避免与别的插件冲突导致填充棒整台不能用。
     */
    private static boolean hasBuildPermission(Player player, Block block) {
        try {
            BlockBreakEvent e = new BlockBreakEvent(block, player);
            try {
                e.setDropItems(false);
            } catch (Throwable ignored) {
                // 忽略
            }
            Bukkit.getPluginManager().callEvent(e);
            return !e.isCancelled();
        } catch (Throwable t) {
            return true;
        }
    }

    // ------------------------------------------------------------------
    // 补方块
    // ------------------------------------------------------------------

    /**
     * 把一个缺失格补成目标方块。
     *
     * <p>顺序：先 {@code setType} 摆实体方块，再 {@code BlockStorage.store} 写粘液数据。
     * 反过来的话，写 PDC 时方块还不存在，数据会丢。</p>
     *
     * @return true 表示这次真的改动了方块
     */
    private static boolean placeCell(TTSuperMultiBlockMachine.Cell c) {
        try {
            Block block = c.block();
            Material want = c.wantMaterial();
            if (want == null) return false;

            // 已经是目标方块 → 不动（幂等），但仍然要把粘液数据补上（幽灵数据的情况）
            boolean same = block.getType() == want;

            if (!same) {
                if (!want.isBlock()) return false;
                block.setType(want, false);
            }

            String id = c.expectSfId();
            if (id != null && !id.isBlank()) {
                String existing = null;
                try {
                    existing = BlockStorage.checkID(block);
                } catch (Throwable ignored) {
                    // 视为无数据
                }
                if (existing == null || !existing.equalsIgnoreCase(id)) {
                    BlockStorage.store(block, id.toUpperCase(Locale.ROOT));
                }
            }
            return !same;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ==================================================================
    // RSC 系超多方块适配（星眠 / 口木 / HippoTech / 冷殇 …）
    //
    // 这一整段对应原 JS 脚本的 RSC 分支，逻辑与踩过的坑全部照搬：
    //   · 从 SuperMultiBlockManager.getCoreStorage() 取结构实例
    //   · 逐格 isFormedCached 判成型；粘液部件还要额外比对「实体方块是否摆对」
    //   · 先自己把实体方块摆上，再调 buildMultiBlock 让 RSC 写粘液数据
    //     （RSC 的 buildMultiBlock 对 SlimefunMultiBlockPart 只写数据、从不 setType，
    //      反过来会得到「机器能成型但方块是空气」的幽灵结构）
    //   · 必须用 BlockData#getMaterial 而不是 getPlacementMaterial 判"该摆什么"
    // 全程反射：糖然科技要能在没装 RSC 的服务器上正常加载。
    // ==================================================================

    /** RSC 超多方块管理器（静态持有核心表）。 */
    private static final String RSC_MANAGER_CLASS =
            "org.lins.mmmjjkx.rykenslimefuncustomizer.customs.super_multiblock.SuperMultiBlockManager";
    /** RSC 单个超多方块实例。 */
    private static final String RSC_SMB_CLASS =
            "org.lins.mmmjjkx.rykenslimefuncustomizer.customs.super_multiblock.SuperMultiBlock";

    private static volatile boolean rscProbed;
    private static Method mRscCoreStorage;
    private static Method mRscGetLocations;
    private static Method mRscGetPart;
    private static Method mRscIsFormedCached;
    private static Method mRscBuildMultiBlock;

    /** 一个 RSC 待补格。 */
    private record RscCell(Location loc, Material want, BlockData data) {}

    /** 一次 RSC 结构扫描的结果。 */
    private static final class RscScan {
        final Map<String, Integer> needed = new LinkedHashMap<>();
        final Map<String, String> display = new LinkedHashMap<>();
        final List<RscCell> toPlace = new ArrayList<>();
        final List<Location> touched = new ArrayList<>();
        int incomplete;
        int unsupported;
    }

    /**
     * 探测 RSC 的反射入口（只探一次）。
     *
     * <p><b>为什么不直接 import RSC 的类</b>：糖然科技必须能在<b>没装 RSC</b> 的服务器上正常加载，
     * 直接引用会让类加载阶段就抛 {@code NoClassDefFoundError}。全走反射，探测失败即当作
     * 「这台服没有 RSC 系结构」静默跳过。</p>
     */
    private static boolean probeRsc() {
        if (rscProbed) return mRscCoreStorage != null;
        rscProbed = true;
        try {
            Class<?> mgr = Class.forName(RSC_MANAGER_CLASS);
            mRscCoreStorage = mgr.getMethod("getCoreStorage");
            Class<?> smbCls = Class.forName(RSC_SMB_CLASS);
            mRscGetLocations = smbCls.getMethod("getLocations");
            mRscGetPart = smbCls.getMethod("getPart", Location.class);
            mRscIsFormedCached = smbCls.getMethod("isFormedCached", Location.class);
            mRscBuildMultiBlock = smbCls.getMethod("buildMultiBlock", Player.class);
        } catch (Throwable t) {
            mRscCoreStorage = null;
            return false;
        }
        return true;
    }

    /** 从 RSC 的核心表里取该位置对应的超多方块实例；不是 RSC 结构返回 null。 */
    private static Object rscSuperMultiBlock(Block core) {
        if (!probeRsc()) return null;
        try {
            Object map = mRscCoreStorage.invoke(null);
            if (!(map instanceof Map<?, ?> m)) return null;
            return m.get(core.getLocation());
        } catch (Throwable t) {
            return null;
        }
    }

    /** 沿继承链找字段并读值（RSC 的 target / blockData 是 protected）。 */
    private static Object readRscField(Object obj, String name) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /**
     * 这个粘液部件应该摆成什么方块。
     *
     * <p>口径必须用 {@code BlockData#getMaterial}，<b>不能用 getPlacementMaterial</b>——
     * 后者是"客户端看到的材质"，和我们真正 {@code setBlockData} 摆的方块不一致时，
     * 这个部件会永远被判成"不完整"，每次右键都收费重摆、机器永远不成型。</p>
     */
    private static Material rscWantedMaterial(Object part, ItemStack target) {
        Object bdObj = readRscField(part, "blockData");
        if (bdObj instanceof BlockData bd) {
            Material m = bd.getMaterial();
            if (m != null && !m.isAir()) return m;
        }
        if (target != null) {
            Material m = target.getType();
            if (m != null && !m.isAir()) return m;
        }
        return null;
    }

    /** 扫一遍 RSC 结构，填 {@code out}。 */
    private static void collectRsc(Object smb, RscScan out) {
        Set<?> locations;
        try {
            Object o = mRscGetLocations.invoke(smb);
            if (!(o instanceof Set<?> set)) return;
            locations = set;
        } catch (Throwable t) {
            return;
        }

        for (Object raw : locations) {
            if (!(raw instanceof Location loc)) continue;
            Object part;
            try {
                part = mRscGetPart.invoke(smb, loc);
            } catch (Throwable t) {
                continue;
            }
            if (part == null) continue;

            boolean formed = false;
            try {
                formed = Boolean.TRUE.equals(mRscIsFormedCached.invoke(smb, loc));
            } catch (Throwable ignored) {
                // 视作未成型
            }

            String cls = part.getClass().getName();

            if (cls.contains("VanillaMultiBlockPart")) {
                // 原版方块部件：RSC 的 buildMultiBlock 会自己 setType + setBlockData，
                // 我们只负责统计材料，但要把它算进"会被改动的位置"去过权限检查
                if (formed) continue;
                Object bdObj = null;
                try {
                    bdObj = part.getClass().getMethod("getBlockData").invoke(part);
                } catch (Throwable ignored) {
                    // 取不到就跳过这一格
                }
                if (!(bdObj instanceof BlockData bd)) continue;
                Material mat = bd.getMaterial();
                if (mat == null || !mat.isItem()) continue;
                String key = KEY_MC + mat.name();
                out.needed.merge(key, 1, Integer::sum);
                out.display.putIfAbsent(key, ZhNames.orEnglish(mat));
                out.incomplete++;
                out.touched.add(loc);

            } else if (cls.contains("SlimefunMultiBlockPart")) {
                // 粘液部件：target 是 SlimefunItemStack（物品 id / 材质都从这里来）
                Object targetObj = readRscField(part, "target");
                ItemStack target = (targetObj instanceof ItemStack it) ? it : null;

                String sfId = null;
                if (targetObj instanceof SlimefunItemStack sis) {
                    try {
                        sfId = sis.getItemId();
                    } catch (Throwable ignored) {
                        // 退到下面
                    }
                }
                if (sfId == null || sfId.isBlank()) {
                    out.incomplete++;
                    if (out.unsupported < 12) {
                        TT.log("[填充] RSC 部件取不到 id（位置 " + loc.getBlockX() + ","
                                + loc.getBlockY() + "," + loc.getBlockZ() + "）");
                    }
                    out.unsupported++;
                    continue;
                }

                Material want = rscWantedMaterial(part, target);
                Material cur = null;
                try {
                    cur = loc.getBlock().getType();
                } catch (Throwable ignored) {
                    // 视为未知
                }
                boolean blockOk = (want != null && cur == want);

                // 数据在、方块也对 → 这格真的完整
                if (formed && blockOk) continue;

                // 缺数据或缺方块都要收材料：免费补一个粘液方块 = 玩家挖掉就能拿物品 ⇒ 刷物
                String key = KEY_SF + sfId.toLowerCase(Locale.ROOT);
                out.needed.merge(key, 1, Integer::sum);
                out.display.putIfAbsent(key, rscDisplayName(sfId, target));
                out.incomplete++;
                out.touched.add(loc);

                if (!blockOk && want != null) {
                    Object bdObj = readRscField(part, "blockData");
                    BlockData bd = (bdObj instanceof BlockData b) ? b : null;
                    out.toPlace.add(new RscCell(loc, want, bd));
                }

            } else {
                // MultiBlockMultiBlockPart（部件是另一台多方块）/ CustomMultiBlockPart（脚本定义）
                // ——按需求不做支持，跳过并计数
                out.incomplete++;
                out.unsupported++;
                out.touched.add(loc);
            }
        }
    }

    /** 粘液部件的展示名：优先物品显示名，退回 id。 */
    private static String rscDisplayName(String sfId, ItemStack target) {
        try {
            ItemStack it = null;
            if (target != null) {
                it = target;
            } else {
                SlimefunItem sf = SlimefunItem.getById(sfId.toUpperCase(Locale.ROOT));
                if (sf != null) it = sf.getItem();
            }
            if (it != null && it.getItemMeta() != null && it.getItemMeta().hasDisplayName()) {
                return it.getItemMeta().getDisplayName();
            }
        } catch (Throwable ignored) {
            // 退到 id
        }
        return sfId;
    }

    /** 摆一个 RSC 部件格：优先按部件自带的 BlockData，退到材质。 */
    private static boolean placeRscCell(RscCell cell) {
        try {
            Block block = cell.loc().getBlock();
            if (block == null) return false;

            BlockData bd = cell.data();
            if (bd != null) {
                Material bdMat = bd.getMaterial();
                if (bdMat != null && bdMat.isBlock()) {
                    if (block.getType() == bdMat) return false;   // 幂等
                    block.setBlockData(bd, false);
                    return true;
                }
            }
            Material want = cell.want();
            if (want == null || !want.isBlock()) return false;
            if (block.getType() == want) return false;
            block.setType(want, false);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 复查：还有多少格未成型（含"数据在但方块不对"的幽灵格）。 */
    private static int rscLeft(Object smb) {
        RscScan after = new RscScan();
        collectRsc(smb, after);
        return after.incomplete;
    }

    /** RSC 系结构的一次填充。流程与 {@link #fill} 对齐：扫描 → 权限 → 收费 → 摆放 → 复查。 */
    private static void fillRsc(Player player, Object smb) {
        RscScan scan = new RscScan();
        collectRsc(smb, scan);

        if (scan.incomplete == 0) {
            player.sendMessage(PREFIX + "这台结构已经是完整的，无需填充");
            return;
        }
        if (scan.needed.isEmpty() && scan.toPlace.isEmpty()) {
            player.sendMessage("§e" + PREFIX + "有 §c" + scan.incomplete
                    + " §e个部件无法自动处理（本棒不支持脚本自定义部件与嵌套多方块部件）");
            return;
        }

        // 权限检查放在收材料之前：没权限就一点都不该动，也不能先把材料扣了
        for (Location loc : scan.touched) {
            Location probeLoc = pickPermissionProbe(loc);
            if (probeLoc == null) continue;
            Block probe = probeLoc.getBlock();
            if (hasBuildPermission(player, probe)) continue;
            player.sendMessage("§c" + PREFIX + "你没有权限修改这里的方块！");
            return;
        }

        boolean creative = false;
        try {
            creative = player.getGameMode() == GameMode.CREATIVE;
        } catch (Throwable ignored) {
            // 取不到模式按生存处理
        }

        if (!creative) {
            List<String> miss = new ArrayList<>();
            for (Map.Entry<String, Integer> e : scan.needed.entrySet()) {
                int have = countNeed(player, e.getKey());
                if (have < e.getValue()) {
                    miss.add(scan.display.getOrDefault(e.getKey(), e.getKey())
                            + " x" + (e.getValue() - have));
                }
            }
            if (!miss.isEmpty()) {
                player.sendMessage("§c缺少材料: " + String.join("、", miss));
                return;
            }
            for (Map.Entry<String, Integer> e : scan.needed.entrySet()) {
                takeNeed(player, e.getKey(), e.getValue());
            }
            try {
                player.updateInventory();
            } catch (Throwable ignored) {
                // 已废弃接口
            }
        }

        // ① 先自己把实体方块摆上（RSC 对粘液部件只写数据、从不 setType）
        int placed = 0;
        for (RscCell cell : scan.toPlace) {
            if (placeRscCell(cell)) placed++;
        }

        // ② 再让 RSC 写粘液数据 / 摆它自己那部分原版方块部件
        try {
            mRscBuildMultiBlock.invoke(smb, player);
        } catch (Throwable t) {
            TT.log("[填充] 调用 RSC buildMultiBlock 失败: " + t);
        }

        int left = rscLeft(smb);
        if (left > 0) {
            player.sendMessage("§e" + PREFIX + "已补 " + placed + " 处方块，但还有 §c" + left
                    + " §e个部件没能成型（可能是脚本自定义部件或嵌套多方块部件，请手动放置）");
        } else {
            player.sendMessage(creative
                    ? "§a" + PREFIX + "搭建完成（创造模式 · 一键填充）"
                    : "§a" + PREFIX + "搭建完成");
        }
    }

    @Override
    public Iterable<Listener> listeners() {
        // 右键入口走 ScriptItem → invoke("onUse")，无需自注册监听器
        return Collections.emptyList();
    }
}
