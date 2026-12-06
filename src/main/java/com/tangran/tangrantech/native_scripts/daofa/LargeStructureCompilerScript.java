package com.tangran.tangrantech.native_scripts.daofa;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.native_scripts.NativeLifecycleScript;
import com.tangran.tangrantech.util.AddonPaths;
import com.tangran.tangrantech.util.Perms;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

/**
 * 「道法/大型结构编译器」的原生实现（物品 {@code Tr_dxjgbyq}）。
 *
 * <h2>交互</h2>
 * <table border="1">
 *   <caption>操作表</caption>
 *   <tr><th>操作</th><th>行为</th></tr>
 *   <tr><td>左键点方块</td><td>标记 pos1</td></tr>
 *   <tr><td>右键点方块</td><td>标记 pos2（两点到齐后用白色线框圈出整个长方体）</td></tr>
 *   <tr><td>Shift + 右键</td><td>在聊天栏输入文件名 → 导出结构文件</td></tr>
 *   <tr><td>Shift + 左键</td><td>取消本次选择并清掉线框</td></tr>
 * </table>
 *
 * <h2>导出格式</h2>
 * <p>直接产出 {@code super_multi_block_machines.yml} 里 {@code structure} + {@code mapping} 两段，
 * 可以整段粘进 yml。坐标对应关系与 {@code SuperStructure#compile} 一致：</p>
 * <pre>
 *   dx = c - coreOffset[2]     列 → x 递增
 *   dy = coreOffset[0] - l     层 → y 递减（第 1 层 = 最上层）
 *   dz = r - coreOffset[1]     行 → z 递增
 * </pre>
 * <p>所以层的书写顺序是<b>从 y 最大往下</b>，行按 z 递增、列按 x 递增。空气格写 {@code __}
 * （表「不限材质」），不占 mapping 条目。</p>
 *
 * <h2>权限</h2>
 * <p>只有管理员能用（OP 或 {@code tangrantech.admin}）—— 这个工具能读取整个世界坐标，
 * 不该开放给普通玩家。</p>
 */
public final class LargeStructureCompilerScript implements NativeLifecycleScript {

    /** 单边最大格数。结构方块本体上限是 48，这里放到 64 方便整片建筑。 */
    private static final int MAX_EDGE = 64;

    /** 结构文件输出目录（相对插件数据目录）。 */
    private static final String DIR_STRUCTURE = "结构";

    private static final String PREFIX = "§f[§x§D§1§8§B§D§F结构§f] ";

    /** 文件名允许的最大长度。 */
    private static final int MAX_NAME_LEN = 64;

    /** 玩家 → 选区。 */
    private static final Map<UUID, Sel> SELS = new ConcurrentHashMap<>();

    /** 正在等聊天栏输入文件名的玩家。 */
    private static final Set<UUID> AWAITING_NAME = ConcurrentHashMap.newKeySet();

    /** 线框刷新任务（全局一个，遍历所有选区）。 */
    private static BukkitTask outlineTask;

    /** 线框棱的粗细（格），越小越接近结构方块那种细线。 */
    private static final float EDGE_THICKNESS = 0.04f;

    /** 线框材质：纯白、无纹理噪点、不吃光照（配合满亮度）。 */
    private static final Material EDGE_MATERIAL = Material.WHITE_CONCRETE;

    /** 由 {@code NativeScriptRegistry#registerBuiltins} 实例化（无状态，全部走静态表）。 */
    public LargeStructureCompilerScript() {}

    /** 一次选择的两个角 + 已生成的线框实体。 */
    private static final class Sel {
        Location pos1;
        Location pos2;
        /**
         * 12 条棱的实体，<b>持强引用</b>。
         *
         * <p>早先存的是 UUID + {@code Bukkit.getEntity(id)} 反查，但那个 API 只认
         * <b>已加载区块</b>里的实体 —— 站在远处取消选择、或实体所在区块刚好卸载时，
         * 反查拿到 null，实体就删不掉了（玩家看到白框永久残留）。持引用后直接
         * {@code remove()}，不依赖区块加载状态。</p>
         */
        final List<BlockDisplay> outline = new ArrayList<>();
    }

    // ==================================================================
    // 交互入口
    // ==================================================================

    @Override
    public boolean wantsLeftClick() {
        // 左键要用来标 pos1 和「Shift+左键取消」，必须显式声明
        return true;
    }

    @Override
    public Iterable<Listener> listeners() {
        return List.of(new ChatListener(), new QuitListener());
    }

    @Override
    public void onUnload() {
        stopOutline();
        for (Sel sel : SELS.values()) clearOutline(sel);
        SELS.clear();
        AWAITING_NAME.clear();
    }

    @Override
    public Object invoke(String fn, Object... args) {
        if (!"onUse".equals(fn)) return null;
        if (args.length == 0 || !(args[0] instanceof PlayerInteractEvent event)) return Boolean.FALSE;

        try {
            handle(event);
        } catch (Throwable t) {
            TT.log("[结构编译器] 处理交互出错: " + t);
        }
        return Boolean.TRUE;
    }

    private static void handle(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!Perms.admin(player)) {
            player.sendMessage(PREFIX + "§c只有管理员能使用大型结构编译器。");
            return;
        }

        Action action = event.getAction();
        boolean right = action == Action.RIGHT_CLICK_AIR || action == Action.RIGHT_CLICK_BLOCK;
        boolean left = action == Action.LEFT_CLICK_AIR || action == Action.LEFT_CLICK_BLOCK;
        if (!right && !left) return;

        boolean sneak = player.isSneaking();

        // Shift + 右键：等聊天栏输入文件名
        if (right && sneak) {
            event.setCancelled(true);
            Sel sel = SELS.get(player.getUniqueId());
            if (sel == null || sel.pos1 == null || sel.pos2 == null) {
                player.sendMessage(PREFIX + "§c请先用左键 / 右键各标记一个角块。");
                return;
            }
            AWAITING_NAME.add(player.getUniqueId());
            player.sendMessage(PREFIX + "§e请在聊天栏输入文件名（输入 §f取消§e 放弃）");
            player.sendMessage(PREFIX + "§7例如：§fTR_XSJQ§7 → 输出 §f结构/TR_XSJQ.txt");
            return;
        }

        // Shift + 左键：取消本次选择
        if (left && sneak) {
            event.setCancelled(true);
            clearSel(player);          // ← 必须走这里：它会 remove 掉 12 条棱实体
            player.sendMessage(PREFIX + "§7已取消选择，线框已清除。");
            return;
        }

        Block block = event.getClickedBlock();
        if (block == null) {
            player.sendMessage(PREFIX + "§e请对着一个方块操作（空挥不会记录坐标）。");
            event.setCancelled(true);
            return;
        }

        // 防止真的把方块挖掉 / 误开方块界面
        event.setCancelled(true);

        if (left) {
            setPos(player, block.getLocation(), true);
        } else {
            setPos(player, block.getLocation(), false);
        }
    }

    // ==================================================================
    // 选区
    // ==================================================================

    private static void setPos(Player player, Location loc, boolean first) {
        Sel sel = SELS.computeIfAbsent(player.getUniqueId(), k -> new Sel());
        // 换世界时另起一次选择，避免两个角在不用维度里算出天文尺寸的框
        if (sel.pos1 != null && sel.pos1.getWorld() != null
                && !sel.pos1.getWorld().equals(loc.getWorld())) {
            clearOutline(sel);         // 旧世界的框先拆掉，否则会留在那边
            sel.pos1 = null;
            sel.pos2 = null;
        }
        if (first) sel.pos1 = loc.clone();
        else sel.pos2 = loc.clone();

        player.sendMessage(PREFIX + "§a已标记 §fpos" + (first ? "1" : "2")
                + " §7= §f" + loc.getBlockX() + ", " + loc.getBlockY() + ", " + loc.getBlockZ());

        if (sel.pos1 == null || sel.pos2 == null) {
            player.sendMessage(PREFIX + "§7再标记另一个角块即可完成选择。");
            return;
        }

        int sx = Math.abs(sel.pos1.getBlockX() - sel.pos2.getBlockX()) + 1;
        int sy = Math.abs(sel.pos1.getBlockY() - sel.pos2.getBlockY()) + 1;
        int sz = Math.abs(sel.pos1.getBlockZ() - sel.pos2.getBlockZ()) + 1;

        if (sx > MAX_EDGE || sy > MAX_EDGE || sz > MAX_EDGE) {
            clearOutline(sel);         // 撤销 pos2 的同时把残框拆掉
            sel.pos2 = null;
            player.sendMessage(PREFIX + "§c选区太大：§f" + sx + "×" + sy + "×" + sz
                    + "§c（单边上限 " + MAX_EDGE + "）。已撤销 pos2，请重新标记。");
            return;
        }

        player.sendMessage(PREFIX + "§a选区就绪：§f" + sx + " × " + sy + " × " + sz
                + " §7（" + (sx * sy * sz) + " 格）");
        player.sendMessage(PREFIX + "§7Shift+右键 输入文件名导出；Shift+左键 取消。");
        rebuildOutline(player, sel);   // 立刻出框，不用等下一个周期
        ensureOutline();
    }

    /** 清掉某个玩家的选区（Quit / 取消时用），连同 12 条棱实体一起删掉。 */
    private static void clearSel(Player player) {
        Sel sel = SELS.remove(player.getUniqueId());
        if (sel != null) clearOutline(sel);
        AWAITING_NAME.remove(player.getUniqueId());
        if (SELS.isEmpty()) stopOutline();
    }

    // ==================================================================
    // 白色线框（结构方块同款观感：12 条棱）
    // ==================================================================

    private static void ensureOutline() {
        if (outlineTask != null) return;
        outlineTask = Bukkit.getScheduler().runTaskTimer(
                TT.plugin(), LargeStructureCompilerScript::tickOutline, 20L, 12L);
    }

    private static void stopOutline() {
        if (outlineTask != null) {
            try {
                outlineTask.cancel();
            } catch (Throwable ignored) {
                // 忽略
            }
            outlineTask = null;
        }
    }

    private static void tickOutline() {
        if (SELS.isEmpty()) {
            stopOutline();
            return;
        }
        for (Map.Entry<UUID, Sel> e : SELS.entrySet()) {
            Player viewer = Bukkit.getPlayer(e.getKey());
            if (viewer == null || !viewer.isOnline()) continue;
            Sel sel = e.getValue();
            if (sel.pos1 == null) continue;
            // 实体可能因为区块卸载被清掉；发现失效就重建
            if (!outlineAlive(sel)) {
                try {
                    rebuildOutline(viewer, sel);
                } catch (Throwable t) {
                    TT.log("[结构编译器] 重建线框失败: " + t);
                }
            }
        }
    }

    /** 12 个线框实体是否都还在（区块卸载后 isValid() 会变 false）。 */
    private static boolean outlineAlive(Sel sel) {
        if (sel.outline.size() != 12) return false;
        for (BlockDisplay d : sel.outline) {
            if (d == null || !d.isValid()) return false;
        }
        return true;
    }

    /** 删掉旧的 12 条棱实体。持有引用，不依赖 Bukkit.getEntity 的区块加载条件。 */
    private static void clearOutline(Sel sel) {
        if (sel == null) return;
        for (BlockDisplay d : sel.outline) {
            if (d == null) continue;
            try {
                if (d.isValid()) d.remove();
            } catch (Throwable ignored) {
                // 已经没了就算了
            }
        }
        sel.outline.clear();
    }

    /**
     * 重建线框：12 条棱各用一个 {@link BlockDisplay}。
     *
     * <p>为什么不用粒子：结构方块那种框是<b>连续实线</b>，粒子再怎么加密都是断续的点，
     * 远看就是一团白雾，观感差一个档次。{@code BlockDisplay} 能把一个方块渲染成任意缩放的
     * 实心柱，缩到 0.04 格就是一条白线 —— 这才像原版。</p>
     *
     * <p>方块模型本身是 1x1x1，三个轴独立缩放就能得到任意朝向的柱体，
     * <b>不需要旋转</b>：沿 X 用（长，细，细），沿 Y 用（细，长，细），沿 Z 用（细，细，长）。</p>
     */
    private static void rebuildOutline(Player viewer, Sel sel) {
        clearOutline(sel);
        if (sel.pos1 == null) return;
        World world = sel.pos1.getWorld();
        if (world == null) return;
        Location b2 = sel.pos2 != null ? sel.pos2 : sel.pos1;
        if (b2.getWorld() == null || !b2.getWorld().equals(world)) return;

        // 线框画在方块边界上，所以上界 +1
        double x0 = Math.min(sel.pos1.getBlockX(), b2.getBlockX());
        double x1 = Math.max(sel.pos1.getBlockX(), b2.getBlockX()) + 1.0;
        double y0 = Math.min(sel.pos1.getBlockY(), b2.getBlockY());
        double y1 = Math.max(sel.pos1.getBlockY(), b2.getBlockY()) + 1.0;
        double z0 = Math.min(sel.pos1.getBlockZ(), b2.getBlockZ());
        double z1 = Math.max(sel.pos1.getBlockZ(), b2.getBlockZ()) + 1.0;

        // 12 条棱：每个方向 4 条，由「另外两个轴」的 2×2 组合决定
        for (double y : new double[]{y0, y1}) {          // 沿 X：固定 y、z
            for (double z : new double[]{z0, z1}) {
                edge(viewer, sel, world, x0, y, z, x1, y, z);
            }
        }
        for (double x : new double[]{x0, x1}) {          // 沿 Y：固定 x、z
            for (double z : new double[]{z0, z1}) {
                edge(viewer, sel, world, x, y0, z, x, y1, z);
            }
        }
        for (double x : new double[]{x0, x1}) {          // 沿 Z：固定 x、y
            for (double y : new double[]{y0, y1}) {
                edge(viewer, sel, world, x, y, z0, x, y, z1);
            }
        }
    }

    /** 生成一条棱（一个拉长的白色方块实体），只让 {@code viewer} 看见。 */
    private static void edge(Player viewer, Sel sel, World world,
                             double x1, double y1, double z1,
                             double x2, double y2, double z2) {
        float sx = (float) Math.max(Math.abs(x2 - x1), EDGE_THICKNESS);
        float sy = (float) Math.max(Math.abs(y2 - y1), EDGE_THICKNESS);
        float sz = (float) Math.max(Math.abs(z2 - z1), EDGE_THICKNESS);

        Location mid = new Location(world, (x1 + x2) / 2, (y1 + y2) / 2, (z1 + z2) / 2);
        // Minecraft 的显示实体变换顺序是 T * L * S * R —— 平移最后应用、作用在「已缩放」的
        // 坐标上。所以要把缩放后的模型中心 (0.5*sx, 0.5*sy, 0.5*sz) 挪回原点，平移量必须
        // 跟着 scale 一起变；写死 (-0.5,-0.5,-0.5) 只有等比缩放的方块才对，细长棱会整条偏移。
        Vector3f translation = new Vector3f(-0.5f * sx, -0.5f * sy, -0.5f * sz);
        BlockDisplay display = world.spawn(mid, BlockDisplay.class, d -> {
            d.setBlock(EDGE_MATERIAL.createBlockData());
            d.setTransformation(new Transformation(
                    translation,
                    new AxisAngle4f(0f, 0f, 0f, 1f),
                    new Vector3f(sx, sy, sz),
                    new AxisAngle4f(0f, 0f, 0f, 1f)));
            d.setBrightness(new Display.Brightness(15, 15));   // 洞穴/夜里也是纯白
            d.setViewRange(4.0f);                              // 远处也看得见
            d.setShadowRadius(0f);
            d.setShadowStrength(0f);
            d.setBillboard(Display.Billboard.FIXED);
            d.setVisibleByDefault(false);                      // 默认谁都不显示
            d.setPersistent(false);                            // 重启不残留实体
            d.setGravity(false);
            d.setInvulnerable(true);
        });
        viewer.showEntity(TT.plugin(), display);               // 只发给选区主人
        sel.outline.add(display);                              // 存引用，取消时直接 remove
    }

    // ==================================================================
    // 导出
    // ==================================================================

    /** 聊天栏输入：只在「等着填文件名」时拦截。 */
    private static final class ChatListener implements Listener {
        @EventHandler(priority = EventPriority.LOWEST)
        public void onChat(AsyncChatEvent event) {
            Player player = event.getPlayer();
            if (!AWAITING_NAME.remove(player.getUniqueId())) return;

            // 吃掉这条消息，不让它变成公开聊天
            event.setCancelled(true);

            String text = PlainTextComponentSerializer.plainText()
                    .serialize(event.message()).trim();
            // 回主线程：要读方块、写文件
            Bukkit.getScheduler().runTask(TT.plugin(), () -> saveStructure(player, text));
        }
    }

    /** 下线时清掉选区与等待状态，免得线框任务永远空转。 */
    private static final class QuitListener implements Listener {
        @EventHandler
        public void onQuit(PlayerQuitEvent event) {
            clearSel(event.getPlayer());
        }
    }

    private static void saveStructure(Player player, String rawName) {
        Sel sel = SELS.get(player.getUniqueId());
        if (sel == null || sel.pos1 == null || sel.pos2 == null) {
            player.sendMessage(PREFIX + "§c选区已失效，请重新标记两个角块。");
            return;
        }
        if (rawName == null || rawName.isBlank() || "取消".equals(rawName) || "cancel".equalsIgnoreCase(rawName)) {
            player.sendMessage(PREFIX + "§7已取消导出。");
            return;
        }

        String name = sanitizeFileName(rawName);
        if (name.isEmpty()) {
            player.sendMessage(PREFIX + "§c文件名不能只有非法字符（\\ / : * ? \" < > | 都不允许）。");
            return;
        }

        String body;
        try {
            body = buildStructureText(sel);
        } catch (Throwable t) {
            TT.log("[结构编译器] 生成结构文本失败: " + t);
            player.sendMessage(PREFIX + "§c生成失败：" + t.getMessage());
            return;
        }
        if (body == null) {
            player.sendMessage(PREFIX + "§c两个角块不在同一个世界，无法导出。");
            return;
        }

        try {
            File dir = AddonPaths.configDir(DIR_STRUCTURE);
            File out = new File(dir, name + ".txt");
            Files.write(out.toPath(), body.getBytes(StandardCharsets.UTF_8));
            int lines = body.split("\n", -1).length;
            player.sendMessage(PREFIX + "§a已导出：§f" + out.getAbsolutePath());
            player.sendMessage(PREFIX + "§7共 " + lines + " 行，可直接粘进 "
                    + "§fsuper_multi_block_machines.yml§7 的 structure + mapping。");
            try {
                player.playSound(player.getLocation(), "ui.toast.challenge_complete", 0.7f, 1.2f);
            } catch (Throwable ignored) {
                // 忽略
            }
        } catch (Throwable t) {
            TT.log("[结构编译器] 写文件失败: " + t);
            player.sendMessage(PREFIX + "§c写文件失败：" + t.getMessage());
        }
    }

    /** 文件名清洗：去掉路径分隔符与 Windows 非法字符，空白转下划线。 */
    private static String sanitizeFileName(String raw) {
        String s = raw.trim().replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        s = s.replaceAll("_+", "_");
        if (s.length() > MAX_NAME_LEN) s = s.substring(0, MAX_NAME_LEN);
        // 去掉首尾的下划线与点（Windows 上 ".txt" / 尾部点会出问题）
        s = s.replaceAll("^[_.]+", "").replaceAll("[_.]+$", "");
        return s;
    }

    /**
     * 把选区编码成 yml 片段（structure + mapping）。
     *
     * @return 文件内容；两个角不在同一世界时返回 null
     */
    private static String buildStructureText(Sel sel) {
        World world = sel.pos1.getWorld();
        if (world == null) return null;
        if (sel.pos2.getWorld() == null || !sel.pos2.getWorld().equals(world)) return null;

        int minX = Math.min(sel.pos1.getBlockX(), sel.pos2.getBlockX());
        int maxX = Math.max(sel.pos1.getBlockX(), sel.pos2.getBlockX());
        int minY = Math.min(sel.pos1.getBlockY(), sel.pos2.getBlockY());
        int maxY = Math.max(sel.pos1.getBlockY(), sel.pos2.getBlockY());
        int minZ = Math.min(sel.pos1.getBlockZ(), sel.pos2.getBlockZ());
        int maxZ = Math.max(sel.pos1.getBlockZ(), sel.pos2.getBlockZ());

        // 方块种类 → token
        Map<String, String> tokenOf = new LinkedHashMap<>();
        List<String[]> mapping = new ArrayList<>();      // {token, type, id}

        StringBuilder sb = new StringBuilder(4096);
        sb.append("# 由「大型结构编译器」导出（可直接粘进 super_multi_block_machines.yml）\n");
        sb.append("# 范围：x ").append(minX).append("..").append(maxX)
          .append("，y ").append(minY).append("..").append(maxY)
          .append("，z ").append(minZ).append("..").append(maxZ).append('\n');
        sb.append("# 第 1 层 = 最上层（y=").append(maxY).append("），层号往下递减\n");
        sb.append("# 行 = z 递增，列 = x 递增；__ = 不限材质（该格是空气）\n");
        sb.append("# 生成于 ").append(LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append('\n');
        sb.append("structure:\n");

        for (int y = maxY; y >= minY; y--) {
            boolean firstRow = true;
            for (int z = minZ; z <= maxZ; z++) {
                sb.append(firstRow ? "- - " : "  - ");
                firstRow = false;
                for (int x = minX; x <= maxX; x++) {
                    if (x > minX) sb.append(' ');
                    Block block = world.getBlockAt(x, y, z);
                    sb.append(tokenFor(block, tokenOf, mapping));
                }
                sb.append('\n');
            }
        }

        sb.append("mapping:\n");
        if (mapping.isEmpty()) {
            sb.append("  # 整个选区都是空气，没有可登记的方块\n");
        } else {
            for (String[] row : mapping) {
                sb.append("  ").append(row[0]).append(":\n");
                sb.append("    material_type: ").append(row[1]).append('\n');
                sb.append("    material: ").append(row[2]).append('\n');
                // 第 4 项是方块状态；没有状态（纯材质方块）就不写这一行
                if (row.length > 3 && row[3] != null && !row[3].isBlank()) {
                    sb.append("    block_data: \"").append(row[3]).append("\"\n");
                }
            }
        }
        return sb.toString();
    }

    /** 某一格对应的 token；首次出现的方块类型分配 a1、a2…… */
    private static String tokenFor(Block block, Map<String, String> tokenOf, List<String[]> mapping) {
        Material material = block.getType();
        if (material.isAir()) return "__";

        String sfid = null;
        try {
            sfid = BlockStorage.checkID(block);
        } catch (Throwable ignored) {
            // 没有粘液数据就是普通方块
        }

        // 方块状态：楼梯朝向、漏斗方向、滴水石锥方向、栅栏连接、墙的连接…
        // 有状态的方块（getAsString 带 [）才记录，铁块这类纯材质不写，yml 更干净
        String blockData = null;
        try {
            String raw = block.getBlockData().getAsString();
            if (raw != null && raw.indexOf('[') >= 0) {
                blockData = raw;
            }
        } catch (Throwable ignored) {
            // 取不到状态就只按材质
        }

        String key;
        String type;
        String id;
        if (sfid != null && !sfid.isBlank()) {
            // 粘液方块：id 已经唯一，状态只作附加信息
            key = "sf:" + sfid + "|" + (blockData == null ? "" : blockData);
            type = "slimefun";
            id = sfid;
        } else {
            key = "mc:" + material.name() + "|" + (blockData == null ? "" : blockData);
            type = "mc";
            id = material.name().toLowerCase(Locale.ROOT);
        }

        String exist = tokenOf.get(key);
        if (exist != null) return exist;

        String token = "a" + (tokenOf.size() + 1);
        tokenOf.put(key, token);
        mapping.add(new String[]{token, type, id, blockData});
        return token;
    }
}
