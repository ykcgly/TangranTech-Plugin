package com.tangran.tangrantech.machines.superblock;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.TTSuperMultiBlockMachine;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;

/**
 * 超多方块的「结构构造器」——口木科技同款坐标表模型。
 *
 * <p>yml 里的 {@code structure} 仍是 RSC 的「层 → 行 → 列字符矩阵」+ {@code mapping}，
 * <b>配置格式与物品 ID 完全不变</b>；本类在机器注册时把它<b>一次性编译</b>成
 * 「相对核心的坐标表」{@link StructureBlock}{@code (dx, dy, dz, material, sfId)}，
 * 后续所有结构判定 / 缺块收集 / 投影建档都只读这张表，不再各自重复解析字符矩阵。</p>
 *
 * <p>对齐口木 {@code JianLingShiSupport} 的三件套：
 * {@link #checkStructure}（全表检查，首错即返）、{@link #collectMissing}
 * （全量缺块，世界绝对坐标）、{@link #rot} 风格的四向旋转。
 * 旋转直接复用 {@link SuperBlocks.Dir#rx}/{@link #rz} —— 两边公式已逐项核对一致
 * （EAST(-z,x) / SOUTH(-x,-z) / WEST(z,-x)），无需另造一套。</p>
 *
 * <p>两个与口木的差异是有意保留的糖然语义：</p>
 * <ol>
 *   <li><b>比对规则走 {@link TTSuperMultiBlockMachine#matchesBlock}</b>：粘液格按 id、
 *       原版按材质，且支持水/岩浆（含水方块 waterlogged 也算有水）——口木只比
 *       {@code block.getType().name()}，直接照搬会让 yml 里的 {@code a6: water} 永远判缺失；</li>
 *   <li><b>坐标表含核心格 {@code (0,0,0)}</b>（与口木 {@code buildStructure()} 一致），
 *       但 {@link #cells} 供 {@link SuperBlocks} 建档时会排除核心，保持 RSC
 *       {@code blockParts.remove(corePos)} 的原有行为。</li>
 * </ol>
 */
public final class SuperStructure {

    /** 相对核心（基准朝向 NORTH）的一格结构；material 为期望材质，sfId 非空则是粘液物品。 */
    public record StructureBlock(int x, int y, int z, Material material, String sfId,
                                 String blockData) {

        /** 兼容旧调用（不带方块状态）。 */
        public StructureBlock(int x, int y, int z, Material material, String sfId) {
            this(x, y, z, material, sfId, null);
        }

        public TTSuperMultiBlockMachine.Expect expect() {
            return new TTSuperMultiBlockMachine.Expect(material, sfId, blockData);
        }

        public String label() {
            return sfId != null && !sfId.isEmpty() ? sfId : material.name();
        }
    }

    /** 一处缺失：世界绝对坐标 + 需要摆成的材质 + 需要的粘液 id（可为 null）。 */
    public record MissingBlock(Location location, Material material, String sfId) {}

    /** 结构检查里已解析的一格（世界绝对坐标）。 */
    public record ResolvedBlock(int x, int y, int z, Material material, String sfId) {}

    /** 口木同款检查结果：valid + 错误清单（首错即返时只有一条）+ 已解析格。 */
    public record StructureCheck(boolean valid, List<String> errors, List<ResolvedBlock> blocks) {}

    /** 一格的现状快照（供「大型结构填充棒」统计与补齐）。 */
    /**
     * 结构里的一格。
     *
     * @param wantBlockData 该格期望的方块状态，<b>已按当前机器朝向旋转完毕</b>，
     *                      直接用即可（不要再次旋转）
     * @param core 是否是「核心格」—— 核心的朝向由玩家放置时决定，
     *             填充不能改它的 block_data，投影也不该画它（它已经在位）
     */
    public record Cell(Location location, Material wantMaterial, String expectSfId,
                       String wantBlockData, boolean ok, boolean core) {

        /** 兼容旧调用（不带方块状态 / 不带 core 标记）。 */
        public Cell(Location location, Material wantMaterial, String expectSfId, boolean ok) {
            this(location, wantMaterial, expectSfId, null, ok, false);
        }

        public Cell(Location location, Material wantMaterial, String expectSfId,
                    String wantBlockData, boolean ok) {
            this(location, wantMaterial, expectSfId, wantBlockData, ok, false);
        }
    }

    private final List<StructureBlock> blocks;

    /**
     * yml 导出时的基准朝向。
     *
     * <p>yml 里的坐标是「玩家面朝某个方向搭完直接导出」的字面值，那个方向就是
     * baseDir。引擎判定/投影/填充时传入的是<b>机器实际朝向</b>，
     * 两者相差的部分才是真正要旋转的步数。</p>
     *
     * <p>这样无论 yml 是朝北、朝东还是朝南导出的，只要 base_dir 写对，
     * 摆出来的结构就永远和配置一致 —— 不需要在代码里硬编码任何补偿。</p>
     */
    private final SuperBlocks.Dir baseDir;

    private SuperStructure(List<StructureBlock> blocks, SuperBlocks.Dir baseDir) {
        this.blocks = List.copyOf(blocks);
        this.baseDir = baseDir == null ? SuperBlocks.Dir.NORTH : baseDir;
    }

    /** 该结构配置的基准朝向。 */
    public SuperBlocks.Dir baseDir() {
        return baseDir;
    }

    /**
     * 把 yml 的字符矩阵编译成坐标表。
     *
     * <p>坐标公式与旧 {@code SuperBlocks.buildInst} / {@code TTSuperMultiBlockMachine.isFormed}
     * 逐字一致：{@code dx = c - coreOffset[2]}、{@code dy = coreOffset[0] - l}、
     * {@code dz = r - coreOffset[1]}。空 token（{@code "__"}）与 AIR 不进表 —— 它们表示
     * 「这格不限材质」，本来就不参与比对。</p>
     */
    public static SuperStructure compile(List<List<List<String>>> structure,
                                         Map<String, TTSuperMultiBlockMachine.Expect> mapping,
                                         int[] coreOffset) {
        return compile(structure, mapping, coreOffset, SuperBlocks.Dir.NORTH);
    }

    /** 带基准朝向的版本：yml 不是朝北导出时用它。 */
    public static SuperStructure compile(List<List<List<String>>> structure,
                                         Map<String, TTSuperMultiBlockMachine.Expect> mapping,
                                         int[] coreOffset,
                                         SuperBlocks.Dir baseDir) {
        List<StructureBlock> out = new ArrayList<>();
        if (structure == null || mapping == null || coreOffset == null || coreOffset.length < 3) {
            return new SuperStructure(out, baseDir);
        }
        for (int l = 0; l < structure.size(); l++) {
            List<List<String>> rows = structure.get(l);
            if (rows == null) continue;
            for (int r = 0; r < rows.size(); r++) {
                List<String> cols = rows.get(r);
                if (cols == null) continue;
                for (int c = 0; c < cols.size(); c++) {
                    TTSuperMultiBlockMachine.Expect expect = mapping.get(cols.get(c));
                    if (expect == null || expect.material() == null || expect.material().isAir()) continue;
                    out.add(new StructureBlock(
                            c - coreOffset[2],
                            coreOffset[0] - l,
                            r - coreOffset[1],
                            expect.material(), expect.sfId(), expect.blockData()));
                }
            }
        }
        return new SuperStructure(out, baseDir);
    }

    /** 基准朝向下的坐标表（不可变，含核心格）。 */
    public List<StructureBlock> blocks() { return blocks; }

    public boolean isEmpty() { return blocks.isEmpty(); }

    private static boolean isCore(StructureBlock b) {
        return b.x() == 0 && b.y() == 0 && b.z() == 0;
    }

    /**
     * 核心的朝向。优先级：
     *
     * <ol>
     *   <li><b>方块自身的 {@code facing}</b> —— 发射器 / 雕纹书架 / 钟 / 熔炉这些
     *       有朝向的方块，玩家放的时候就已经决定了朝向，这是最直观也最可靠的来源。
     *       之前只读 {@code TTHorizonDirection}，一旦那条持久化没写进去（旧核心、
     *       写入失败、存档迁移），朝向就永远是默认 NORTH，玩家朝东放也显示朝北。</li>
     *   <li>没有 facing 的方块，回落到放置时持久化的 {@code TTHorizonDirection}。</li>
     *   <li>都没有 → NORTH。</li>
     * </ol>
     */
    /**
     * 朝向读取缓存：key = world:x:y:z，value = [dir 序号, 方块 BlockData 指纹]。
     *
     * <p>tick 里每台机器每刻都会问一次朝向，每格都去 getBlockData() 太浪费。
     * 用 BlockData 的字符串做指纹，方块状态变了自动失效。</p>
     */
    private static final java.util.Map<String, String[]> DIR_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    private static String dirKey(Location loc) {
        return loc.getWorld().getName() + ":" + loc.getBlockX() + ":"
                + loc.getBlockY() + ":" + loc.getBlockZ();
    }

    public static SuperBlocks.Dir dirOf(Location core) {
        String k = dirKey(core);
        String fingerprint;
        try {
            fingerprint = core.getBlock().getBlockData().getAsString();
        } catch (Throwable t) {
            fingerprint = "?";
        }
        String[] cached = DIR_CACHE.get(k);
        if (cached != null && cached[1].equals(fingerprint)) {
            return SuperBlocks.Dir.valueOf(cached[0]);
        }

        SuperBlocks.Dir result = dirOfUncached(core, fingerprint);
        DIR_CACHE.put(k, new String[]{result.name(), fingerprint});
        if (DIR_CACHE.size() > 1024) DIR_CACHE.clear();
        return result;
    }


    /**
     * 让某格的朝向缓存失效。
     *
     * <p>当前没有调用点（朝向缓存的 key 带 BlockData 指纹，方块一变自动失效），
     * 但方块被拆 / 结构重设时主动清一下更稳，留作 API。</p>
     */
    public static void invalidateDir(Location loc) {
        if (loc != null) DIR_CACHE.remove(dirKey(loc));
    }

    /** 整张朝向缓存清空（reload / 世界卸载时可用）。 */
    public static void invalidateAllDirs() {
        DIR_CACHE.clear();
    }

    private static SuperBlocks.Dir dirOfUncached(Location core, String fingerprint) {
        // ⓪ 玩家手动指定的朝向（核心上 Shift+右键循环设定）——优先级最高。
        //    设过就压过方块 facing，直到玩家循环回「自动」。
        //    值语义见 SuperBlocks#cycleProjectionState："0"~"3" = N/E/S/W，"off" = 投影关闭。
        try {
            String manual = StorageCacheUtils.getData(core, "TTManualDir");
            if (manual != null && !manual.isBlank() && !"off".equals(manual.trim())) {
                int idx = Integer.parseInt(manual.trim());
                SuperBlocks.Dir[] all = {SuperBlocks.Dir.NORTH, SuperBlocks.Dir.EAST,
                        SuperBlocks.Dir.SOUTH, SuperBlocks.Dir.WEST};
                if (idx >= 0 && idx < all.length) return all[idx];
            }
        } catch (Throwable ignored) {
            // 读不到 / 不是数字：按自动处理
        }

        // ① 方块自身的朝向
        try {
            org.bukkit.block.Block b = core.getBlock();
            org.bukkit.block.data.BlockData bd = b.getBlockData();
            if (bd instanceof org.bukkit.block.data.Directional d) {
                switch (d.getFacing()) {
                    case NORTH -> { return SuperBlocks.Dir.NORTH; }
                    case EAST -> { return SuperBlocks.Dir.EAST; }
                    case SOUTH -> { return SuperBlocks.Dir.SOUTH; }
                    case WEST -> { return SuperBlocks.Dir.WEST; }
                    default -> { /* up / down：不是水平朝向，走回落 */ }
                }
            }
        } catch (Throwable ignored) {
            // 读不到方块就回落
        }

        // ② 放置时持久化的朝向
        try {
            String v = StorageCacheUtils.getData(core, "TTHorizonDirection");
            if (v != null && !v.isEmpty()) return SuperBlocks.Dir.valueOf(v);
        } catch (Throwable ignored) {
            // 走兜底
        }

        // ③ 兜底
        return SuperBlocks.Dir.NORTH;
    }



    /** 把一格旋到指定朝向并换成世界绝对坐标。 */
    /**
     * 结构格 → 世界坐标。<b>这里是全类唯一的 baseDir 换算点</b>。
     *
     * <p>所有对外方法接收的都是「机器的实际朝向」（比如玩家朝东放就是 EAST），
     * 由本方法内部减去 baseDir 得到真正要旋转的步数。外部调用方
     * <b>不需要也不应该</b>自己再算一次 effective —— 之前就是因为有的方法算了、
     * 有的没算（checkStructure / cells 漏了），才出现「判定对但提示错、
     * 填了一半又说没填」这种半对半错。</p>
     */
    private Location at(Location core, StructureBlock b, SuperBlocks.Dir actualDir) {
        SuperBlocks.Dir d = effective(actualDir);
        return new Location(core.getWorld(),
                core.getBlockX() + d.rx(b.x(), b.y(), b.z()),
                core.getBlockY() + b.y(),
                core.getBlockZ() + d.rz(b.x(), b.y(), b.z()));
    }

    /** 旋转后的结构格（排除核心），供 {@link SuperBlocks} 建档。 */
    public Map<SuperBlocks.Off, TTSuperMultiBlockMachine.Expect> cells(SuperBlocks.Dir actualDir) {
        Map<SuperBlocks.Off, TTSuperMultiBlockMachine.Expect> map = new LinkedHashMap<>();
        SuperBlocks.Dir d = effective(actualDir);
        for (StructureBlock b : blocks) {
            if (isCore(b)) continue;   // 对齐 RSC blockParts.remove(corePos)
            map.put(new SuperBlocks.Off(d.rx(b.x(), b.y(), b.z()), b.y(),
                            d.rz(b.x(), b.y(), b.z())),
                    b.expect());
        }
        return map;
    }

    /**
     * 该格当前是否符合期望。方块状态的旋转同样在这里换算（和 {@link #at} 用同一个 d），
     * 保证「算出来的位置」和「比对的朝向」永远一致。
     */
    private boolean matches(Location loc, StructureBlock b, SuperBlocks.Dir actualDir) {
        SuperBlocks.Dir d = effective(actualDir);
        return TTSuperMultiBlockMachine.matchesBlock(loc.getBlock(), b.expect(), d);
    }

    /** 口木同款：全表检查，首错即返（保留已解析格清单）。 */
    public StructureCheck checkStructure(Location core, SuperBlocks.Dir dir) {
        List<String> errors = new ArrayList<>();
        List<ResolvedBlock> resolved = new ArrayList<>();
        World w = core.getWorld();
        if (w == null) return new StructureCheck(false, List.of("核心所在世界不可用"), resolved);
        for (StructureBlock b : blocks) {
            Location loc = at(core, b, dir);
            resolved.add(new ResolvedBlock(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(),
                    b.material(), b.sfId()));
            if (!matches(loc, b, dir)) {
                errors.add("位置 (" + (loc.getBlockX() - core.getBlockX()) + ","
                        + (loc.getBlockY() - core.getBlockY()) + ","
                        + (loc.getBlockZ() - core.getBlockZ()) + ") 需要 " + b.label());
                return new StructureCheck(false, errors, resolved);
            }
        }
        return new StructureCheck(true, errors, resolved);
    }

    /** 口木同款：收集全部缺失 / 放错的格（世界绝对坐标，已旋转）。 */
    public List<MissingBlock> collectMissing(Location core, SuperBlocks.Dir dir) {
        List<MissingBlock> out = new ArrayList<>();
        if (core.getWorld() == null) return out;
        for (StructureBlock b : blocks) {
            Location loc = at(core, b, dir);
            if (!matches(loc, b, dir)) out.add(new MissingBlock(loc, b.material(), b.sfId()));
        }
        return out;
    }

    /**
     * 把「机器实际朝向」换算成「相对 baseDir 的旋转步数」。
     *
     * <p>例：baseDir=EAST、机器朝 SOUTH → 顺时针 1 步；
     * baseDir=NORTH、机器朝 NORTH → 0 步（yml 原样）。</p>
     */
    public SuperBlocks.Dir effective(SuperBlocks.Dir actual) {
        if (actual == null) return SuperBlocks.Dir.NORTH;
        int diff = (actual.ordinal() - baseDir.ordinal() + 4) % 4;
        return SuperBlocks.Dir.values()[diff];
    }

    /** 逐格快照，不早退（供大型结构填充棒统计缺失并补齐）。 */
    public List<Cell> scanCells(Location core, SuperBlocks.Dir dir) {
        List<Cell> out = new ArrayList<>();
        if (core.getWorld() == null) return out;
        SuperBlocks.Dir d = effective(dir);
        for (StructureBlock b : blocks) {
            Location loc = at(core, b, dir);
            // Cell 里的 wantBlockData 直接给「已经按当前朝向旋转好的最终状态」——
            // 投影和填充拿到什么就放什么，不需要（也不应该）自己再转一次。
            // 之前两边各自调 rotateBlockDataFor 而且传的 dir 不一致，
            // 结果位置对、方块朝向错（按钮朝错方向就是这么来的）。
            String bd = b.blockData();
            if (bd != null && !bd.isBlank()) {
                try {
                    bd = TTSuperMultiBlockMachine.rotateBlockDataFor(bd, d);
                } catch (Throwable ignored) {
                    // 转不了就用原样
                }
            }
            out.add(new Cell(loc, b.material(), b.sfId(), bd,
                    matches(loc, b, dir), isCore(b)));
        }
        return out;
    }

    /** 结构是否完整成形（含朝向旋转）。 */
    public boolean isFormed(Location core, SuperBlocks.Dir dir) {
        if (blocks.isEmpty() || core.getWorld() == null) return false;
        for (StructureBlock b : blocks) {
            if (!matches(at(core, b, dir), b, dir)) return false;
        }
        return true;
    }

}
