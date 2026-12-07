package com.tangran.tangrantech.load;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.TTSuperMultiBlockMachine;
import com.tangran.tangrantech.machines.supermb.SuperMbCore;
import com.tangran.tangrantech.machines.supermb.SuperMbRecipe;
import com.tangran.tangrantech.machines.supermb.SuperMbSatellite;
import com.tangran.tangrantech.machines.supermb.SuperMbSlot;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import java.util.List;
import java.util.Locale;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

/**
 * 加载 {@code super_mb_machine.yml} —— 大型合成结构。
 *
 * <h2>两种 role</h2>
 * <table border="1">
 *   <caption>条目类型</caption>
 *   <tr><th>{@code role}</th><th>类</th><th>作用</th></tr>
 *   <tr><td>{@code core}（默认）</td><td>{@link SuperMbCore}</td>
 *       <td>主结构：判定整体形状、点名卫星、汇总材料、产出成品</td></tr>
 *   <tr><td>{@code satellite}</td><td>{@link SuperMbSatellite}</td>
 *       <td>卫星结构：自带输入槽，向核心供料，自己不产出</td></tr>
 * </table>
 *
 * <h2>必填 / 可选</h2>
 * <p>必填：{@code item}、{@code item_group}、{@code structure}、{@code mapping}（含 {@code core: true}）。</p>
 * <p>核心额外：{@code output}、{@code recipes}。可选 {@code input} / {@code capacity} /
 * {@code energyPerCraft} / {@code speed} / {@code radius} / {@code recipe_type} / {@code recipe}。</p>
 * <p>卫星额外：{@code input}（建议给，否则没有可放料的槽）。</p>
 */
public final class SuperMbMachineLoader {

    /** 内容文件名（单数 machine，与 super_multi_block_machines.yml 区分）。 */
    public static final String FILE = "super_mb_machine.yml";

    private SuperMbMachineLoader() {}

    public static void load() {
        YamlConfiguration y = Yaml.loadResource(TT.plugin, FILE);
        if (y.getKeys(false).isEmpty()) {
            return;      // 文件不存在 / 为空：静默跳过（这个 content 是可选模块）
        }
        int ok = 0, skip = 0, cores = 0, sats = 0;
        for (String rawId : y.getKeys(false)) {
            ConfigurationSection s = y.getConfigurationSection(rawId);
            if (s == null) continue;
            String id = rawId.toUpperCase(Locale.ROOT);
            try {
                ItemGroup g = TT.group(s.getString("item_group"));
                if (g == null) {
                    MissingItems.record("物品组缺失:" + s.getString("item_group"));
                    skip++;
                    continue;
                }
                ItemStack display = TT.preload.get(id);
                if (display == null) {
                    MissingItems.record("无展示物品:" + id);
                    skip++;
                    continue;
                }

                String role = s.getString("role", "core").toLowerCase(Locale.ROOT);
                int[] input = MachinesLoader.toIntArray(s.getIntegerList("input"));

                List<List<List<String>>> structure = TTSuperMultiBlockMachine.parseStructure(s);
                TTSuperMultiBlockMachine.MappingResult mr =
                        TTSuperMultiBlockMachine.parseMapping(s.getConfigurationSection("mapping"), structure);

                if ("satellite".equals(role)) {
                    // 卫星的类型键默认取 id（小写），也可以在 yml 里用 type 覆盖
                    String type = s.getString("type", id).toLowerCase(Locale.ROOT);
                    int[] output = MachinesLoader.toIntArray(s.getIntegerList("output"));
                    int satEnergy = Math.max(0, s.getInt("energyPerCraft", 0));
                    // 卫星可以自带配方：用自己 input 产自己的 output（与核心并行）
                    List<SuperMbRecipe> satRecipes =
                            SuperMbRecipe.parseAll(s.getConfigurationSection("recipes"), satEnergy);
                    SuperMbSatellite sat = new SuperMbSatellite(g,
                            new SlimefunItemStack(id, display),
                            RecipeTypes.resolve(s.getString("recipe_type", "NULL")),
                            Read.recipe(s.getConfigurationSection("recipe"), 9),
                            type, input, output, satRecipes,
                            Math.max(0, s.getInt("capacity", 0)),
                            satEnergy,
                            Math.max(1, s.getInt("speed", 1)),
                            structure, mr.map, mr.core, readBaseDir(s));
                    sat.register(TT.plugin);
                    sats++;
                } else {
                    String mode = s.getString("mode", "energy").toLowerCase(Locale.ROOT);
                    String scriptId = s.getString("script");
                    boolean scriptOnly = "script".equals(mode);
                    boolean hasScript = scriptId != null && !scriptId.isBlank();

                    if (scriptOnly && !hasScript) {
                        TT.log(FILE + " " + id + ": mode=script 但没写 script，已跳过");
                        skip++;
                        continue;
                    }
                    if (!scriptOnly && !hasScript && !mode.equals("manual") && !mode.equals("energy")) {
                        TT.log(FILE + " " + id + ": 未知 mode=" + mode
                                + "（可用 energy / manual / script），已按 energy 处理");
                        mode = "energy";
                    }

                    int[] output = MachinesLoader.toIntArray(s.getIntegerList("output"));
                    // 纯脚本模式不经过配方系统，产物由脚本自己给，可以没有 output 槽
                    if (output.length == 0 && !scriptOnly) {
                        TT.log(FILE + " " + id + ": 核心没有 output 槽，产物无处可放，已跳过");
                        skip++;
                        continue;
                    }
                    int energyPerCraft = Math.max(0, s.getInt("energyPerCraft", 0));
                    List<SuperMbRecipe> recipes =
                            SuperMbRecipe.parseAll(s.getConfigurationSection("recipes"), energyPerCraft);
                    // 纯脚本模式允许完全没有配方
                    if (recipes.isEmpty() && !scriptOnly) {
                        TT.log(FILE + " " + id + ": 没有任何可用配方，已跳过"
                                + "（若只想让脚本驱动，请写 mode: script）");
                        skip++;
                        continue;
                    }
                    SuperMbCore core = new SuperMbCore(g,
                            new SlimefunItemStack(id, display),
                            RecipeTypes.resolve(s.getString("recipe_type", "NULL")),
                            Read.recipe(s.getConfigurationSection("recipe"), 9),
                            input, output, s.getString("output_to", "core"),
                            Math.max(1, s.getInt("capacity", 1)),
                            energyPerCraft,
                            Math.max(1, s.getInt("speed", 1)),
                            Math.max(1, s.getInt("radius", 12)),
                            recipes,
                            SuperMbSlot.parseAll(s.getConfigurationSection("satellite_slots")),
                            mode,
                            com.tangran.tangrantech.native_scripts.NativeScriptRegistry
                                    .get(s.getString("script")),
                            structure, mr.map, mr.core, readBaseDir(s));
                    core.register(TT.plugin);
                    cores++;
                }
                ok++;
            } catch (Exception e) {
                TT.log(FILE + " " + id + " 注册失败: " + e);
                skip++;
            }
        }
        TT.plugin.getLogger().info(FILE + ": 核心 " + cores + "，卫星 " + sats
                + "（注册 " + ok + "，跳过 " + skip + "）");
    }
    /**
     * 读 {@code base_dir}：该结构 yml 是在哪个朝向下导出的。
     *
     * <p>导出结构时玩家面朝哪，yml 里就是那个方向的字面坐标。引擎判定/投影/填充
     * 拿到的是「机器实际朝向」，两者相差的部分才是真正要旋转的步数。
     * 所以只要这里写对（north/east/south/west），无论玩家怎么摆，结构都能和配置一致。</p>
     *
     * <p>不写默认 north（历史 yml 都是朝北导出的）。</p>
     */
    private static com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir readBaseDir(
            org.bukkit.configuration.ConfigurationSection s) {
        String raw = s.getString("base_dir", "north");
        try {
            return com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir
                    .valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (Throwable t) {
            return com.tangran.tangrantech.machines.superblock.SuperBlocks.Dir.NORTH;
        }
    }

}
