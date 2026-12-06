package com.tangran.tangrantech.machines.supermb;

import com.tangran.tangrantech.TT;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.ItemStack;

/**
 * 「大型合成结构」的一条配方。
 *
 * <h2>与普通机器配方的区别</h2>
 * <p>普通机器（{@code AContainer}）的配方是「固定输入槽 → 固定输出槽」，材料必须躺在
 * 指定格子里。大型合成结构的材料来自<b>多台结构</b>的输入槽（核心自己 + 若干卫星），
 * 所以这里描述的是「总共需要哪些材料、各多少个」，由核心在汇总池里按槽位顺序扣减 ——
 * 玩家把材料放进任意一台在场结构的输入槽都算数。</p>
 *
 * <h2>yml 写法</h2>
 * <pre>
 * recipes:
 *   1:
 *     requires:                 # 需要哪些卫星（id → 最少几个）；省略 = 不需要卫星
 *       TR_SMB_SAT_FIRE: 1
 *       TR_SMB_SAT_WATER: 1
 *     input:                    # 需要的材料（任意在场结构的输入槽汇总）
 *       1: {material_type: mc, material: DIAMOND, amount: 4}
 *       2: {material_type: slimefun, material: TR_X, amount: 2}
 *     seconds: 10
 *     output:
 *       1: {material_type: mc, material: GOLD_INGOT, amount: 2}
 * </pre>
 *
 * <p>{@code input} 段写在配方里（换行缩进），也接受直接平铺在配方下的编号键
 * （与 {@code recipe_machines.yml} 的写法一致）。</p>
 *
 * <p><b>允许没有 input</b>：那就是「生成器」配方 —— 不消耗材料，只按 {@code seconds}
 * 的冷却产出。配合 {@code energyPerCraft: 0} 就是纯白嫖型发电机。</p>
 */
public final class SuperMbRecipe {

    /** 一种材料需求。 */
    public record Need(Material material, String sfId, int amount) {}

    private final String id;
    private final Map<String, Integer> requires;
    private final List<Need> needs;
    private final List<Need> outputs;
    private final int seconds;
    private final int energy;

    private SuperMbRecipe(String id, Map<String, Integer> requires, List<Need> needs,
                          List<Need> outputs, int seconds, int energy) {
        this.id = id;
        this.requires = requires;
        this.needs = needs;
        this.outputs = outputs;
        this.seconds = seconds;
        this.energy = energy;
    }

    public String id() { return id; }

    /**
     * 卫星槽位名（小写） → 最少个数。空表示不需要卫星。
     *
     * <p>两套写法都认：</p>
     * <ul>
     *   <li>核心配了 {@code satellite_slots} → 键是<b>槽位名</b>（如 {@code fire}），
     *       按精确相对位置校验；</li>
     *   <li>核心没配 → 键是<b>卫星类型</b>（如 {@code TR_SMB_SAT_FIRE}），
     *       按半径内数量校验。</li>
     * </ul>
     */
    public Map<String, Integer> requires() { return requires; }

    public List<Need> needs() { return needs; }

    public List<Need> outputs() { return outputs; }

    public int seconds() { return seconds; }

    public int energy() { return energy; }

    // ==================================================================
    // 解析
    // ==================================================================

    /** 解析 {@code recipes} 段里的全部配方；解析失败的跳过并记日志。 */
    public static List<SuperMbRecipe> parseAll(ConfigurationSection recipesSec, int defaultEnergy) {
        List<SuperMbRecipe> out = new ArrayList<>();
        if (recipesSec == null) return out;
        for (String key : recipesSec.getKeys(false)) {
            ConfigurationSection r = recipesSec.getConfigurationSection(key);
            if (r == null) continue;
            try {
                SuperMbRecipe rec = parseOne(key, r, defaultEnergy);
                if (rec != null) out.add(rec);
            } catch (Throwable t) {
                TT.log("super_mb_machine 配方 " + key + " 解析失败: " + t);
            }
        }
        return out;
    }

    private static SuperMbRecipe parseOne(String id, ConfigurationSection r, int defaultEnergy) {
        // requires
        Map<String, Integer> requires = new LinkedHashMap<>();
        ConfigurationSection reqSec = r.getConfigurationSection("requires");
        if (reqSec != null) {
            for (String type : reqSec.getKeys(false)) {
                int n = reqSec.getInt(type, 1);
                if (n > 0) requires.put(type.toLowerCase(Locale.ROOT), n);
            }
        }

        // input：优先 input: 段，其次平铺的编号键
        ConfigurationSection inputSec = r.getConfigurationSection("input");
        List<Need> needs = inputSec != null ? parseNeeds(inputSec) : parseNeeds(r);

        // output：优先 output: 段，其次 outputs: 段，再次平铺的编号键
        ConfigurationSection outputSec = r.getConfigurationSection("output");
        if (outputSec == null) outputSec = r.getConfigurationSection("outputs");
        List<Need> outputs = outputSec != null ? parseNeeds(outputSec) : new ArrayList<>();
        if (outputs.isEmpty()) {
            TT.log("super_mb_machine 配方 " + id + " 没有产物，已跳过");
            return null;
        }
        // 允许空需求：energyPerCraft=0 且无 input 时，这就是一台「生成器」——
        // 不需要材料、不耗电，只靠 seconds 冷却控制产出节奏。
        // （manual 模式下同样合法：玩家右键一次就产出一次。）

        int seconds = Math.max(1, r.getInt("seconds", 1));
        int energy = Math.max(0, r.getInt("energy", defaultEnergy));
        return new SuperMbRecipe(id, requires, needs, outputs, seconds, energy);
    }

    /** 把一段「编号 → {material_type, material, amount}」解析成需求列表。 */
    private static List<Need> parseNeeds(ConfigurationSection sec) {
        List<Need> out = new ArrayList<>();
        if (sec == null) return out;
        for (String key : sec.getKeys(false)) {
            if (!isNumeric(key)) continue;                 // 跳过 requires / seconds 这类同伴键
            ConfigurationSection item = sec.getConfigurationSection(key);
            if (item == null) continue;
            String type = item.getString("material_type", "mc");
            String raw = item.getString("material", "");
            if (raw.isEmpty()) continue;
            int amount = Math.max(1, item.getInt("amount", 1));

            if ("slimefun".equalsIgnoreCase(type)) {
                out.add(new Need(null, raw, amount));
            } else {
                Material m = Material.matchMaterial(raw);
                if (m == null) {
                    TT.log("super_mb_machine 未知材质: " + raw + "（配方里的第 " + key + " 项）");
                    continue;
                }
                out.add(new Need(m, null, amount));
            }
        }
        return out;
    }

    private static boolean isNumeric(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    // ==================================================================
    // 比对
    // ==================================================================

    /** 这个物品堆是否满足某条需求（只比类型/id，不比数量）。 */
    public static boolean matches(ItemStack stack, Need need) {
        if (stack == null || stack.getType().isAir() || need == null) return false;
        if (need.sfId() != null) {
            String id = TT.sfIdOf(stack);
            return id != null && id.equalsIgnoreCase(need.sfId());
        }
        return stack.getType() == need.material();
    }

    /** 需求的显示名（提示用）。 */
    public static String nameOf(Need need) {
        if (need == null) return "?";
        if (need.sfId() != null) {
            try {
                var sf = TT.sfItem(need.sfId());
                if (sf != null && sf.getItem() != null) {
                    String n = com.tangran.tangrantech.native_scripts.daofa.PlayerAssets
                            .displayNameOf(sf.getItem(), null);
                    if (n != null && !n.isBlank()) return n;
                }
            } catch (Throwable ignored) {
                // 取不到名字就用 id
            }
            return need.sfId();
        }
        return need.material() == null ? "?" : need.material().name().toLowerCase(Locale.ROOT);
    }
}
