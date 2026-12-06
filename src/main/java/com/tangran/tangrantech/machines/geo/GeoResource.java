package com.tangran.tangrantech.machines.geo;

import com.tangran.tangrantech.TT;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.block.Biome;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

/**
 * 一种 GEO 自然资源（{@code geo_resources.yml} 的一条），字段与语义对齐 RSC 的
 * {@code geo_resources} 类型。
 *
 * <h2>supply 的三层结构</h2>
 * <pre>
 * supply:
 *   normal:              # 主世界
 *     plains: 800        # 平原类生物群系
 *     ocean: 500         # 海洋类
 *     others: 650        # 其它
 *   nether: 200          # 下界（简写：数字 = 该维度 others 的数量）
 *   the_end: 100         # 末地
 * </pre>
 *
 * <p>世界环境决定用哪一段；主世界再看生物群系归到 plains / ocean / others 哪一档。</p>
 *
 * <h2>数量怎么算</h2>
 * <p>{@code 实际储量 = base ± max_deviation}（下限 0，四舍五入到整数）。
 * 与 Slimefun GEO 的 {@code getDefaultSupply() ± getMaxDeviation()} 同一口径。</p>
 */
public record GeoResource(String id,
                          String itemGroup,
                          String geoName,
                          ItemStack display,
                          int maxDeviation,
                          boolean obtainFromGeoMiner,
                          Map<String, Supply> supply,
                          String dropFrom,
                          int dropChance,
                          int dropAmountMin,
                          int dropAmountMax,
                          String recipeType,
                          Map<String, String> recipe) {

    /** 一个维度下的三档生物群系基数。 */
    public record Supply(int plains, int ocean, int others) {

        /** 该档位对应的基数。 */
        public int of(String biomeKind) {
            return switch (biomeKind == null ? "others" : biomeKind) {
                case "plains" -> plains;
                case "ocean" -> ocean;
                default -> others;
            };
        }

        public boolean isZero() {
            return plains == 0 && ocean == 0 && others == 0;
        }
    }

    /** 该资源在这个维度 / 生物群系档位下的基数；不可出现时返回 0。 */
    public int baseAt(String worldType, String biomeKind) {
        Supply s = supply.get(normalizeWorldType(worldType));
        return s == null ? 0 : s.of(biomeKind);
    }

    /** 该维度下是否可能出现（三档里有任何一档 &gt; 0）。 */
    public boolean availableIn(String worldType) {
        Supply s = supply.get(normalizeWorldType(worldType));
        return s != null && !s.isZero();
    }

    /**
     * 按基数与偏差算一次储量。
     *
     * @param base 该方块位置的基数（{@link #baseAt} 的结果）
     * @param rng  确定性随机源
     * @return 储量（下限 0）
     */
    public int rollAmount(int base, java.util.Random rng) {
        if (base <= 0) return 0;
        int dev = Math.max(0, maxDeviation);
        if (dev == 0) return base;
        int delta = rng.nextInt(dev * 2 + 1) - dev;
        return Math.max(0, base + delta);
    }

    /** 产出物品堆（开凿者发奖用）；构建不出来返回 null。 */
    public ItemStack produce(int amount) {
        if (display == null) return null;
        ItemStack out = display.clone();
        out.setAmount(Math.max(1, Math.min(amount, out.getMaxStackSize())));
        return out;
    }

    // ==================================================================
    // 维度 / 生物群系归一化
    // ==================================================================

    /** Bukkit 的 World.Environment → yml 里的三段名。 */
    public static String normalizeWorldType(String worldType) {
        if (worldType == null) return "normal";
        return switch (worldType.toUpperCase(Locale.ROOT)) {
            case "NETHER" -> "nether";
            case "THE_END", "END" -> "the_end";
            default -> "normal";
        };
    }

    /** 世界 → 段名。 */
    public static String worldTypeOf(org.bukkit.World world) {
        if (world == null) return "normal";
        return switch (world.getEnvironment()) {
            case NETHER -> "nether";
            case THE_END -> "the_end";
            default -> "normal";
        };
    }

    /**
     * 生物群系归到 plains / ocean / others 哪一档。
     *
     * <p>RSC 只给主世界细分了这三档，判定方式是按生物群系的 key 归类 ——
     * 名字里带 {@code plains} 的算平原、带 {@code ocean} 的算海洋，其余都进 others。
     * 这样原版和模组加的生物群系都能落进某一档，不会出现「没归类 → 永远探不到」。</p>
     */
    public static String biomeKindOf(Biome biome) {
        if (biome == null) return "others";
        String key;
        try {
            key = biome.getKey().getKey().toLowerCase(Locale.ROOT);
        } catch (Throwable ignored) {
            key = String.valueOf(biome).toLowerCase(Locale.ROOT);
        }
        if (key.contains("plains") || key.contains("meadow") || key.contains("savanna")) return "plains";
        if (key.contains("ocean") || key.contains("river") || key.contains("beach")) return "ocean";
        return "others";
    }

    // ==================================================================
    // 解析
    // ==================================================================

    /** 解析 {@code geo_resources.yml} 的全部资源；坏条目逐条跳过并记日志。 */
    public static List<GeoResource> parseAll(YamlConfiguration y) {
        List<GeoResource> out = new ArrayList<>();
        if (y == null) return out;
        for (String rawId : y.getKeys(false)) {
            ConfigurationSection s = y.getConfigurationSection(rawId);
            if (s == null) continue;
            try {
                GeoResource r = parseOne(rawId, s);
                if (r != null) out.add(r);
            } catch (Throwable t) {
                TT.log("geo_resources.yml " + rawId + " 解析失败: " + t);
            }
        }
        return out;
    }

    private static GeoResource parseOne(String rawId, ConfigurationSection s) {
        String id = rawId.toUpperCase(Locale.ROOT);

        if (!id.matches("[A-Z0-9_]+")) {
            TT.log("geo_resources.yml " + rawId + ": id 只允许大写字母 / 数字 / 下划线，已跳过");
            return null;
        }

        ConfigurationSection itemSec = s.getConfigurationSection("item");
        if (itemSec == null) {
            TT.log("geo_resources.yml " + id + ": 缺少必填的 item 段，已跳过");
            return null;
        }
        String matType = itemSec.getString("material_type", "mc");
        String matRaw = itemSec.getString("material", "");
        ItemStack display = com.tangran.tangrantech.load.Read.item(itemSec, false);
        if (display == null) {
            if ("slimefun".equalsIgnoreCase(matType)) {
                // 最容易踩的坑：资源条目写得对，但那个粘液物品没在 items.yml 注册
                TT.log("geo_resources.yml " + id + ": 引用的粘液物品「" + matRaw
                        + "」取不到（items.yml 里没有注册它，或 id 拼错），已跳过");
            } else {
                TT.log("geo_resources.yml " + id + ": item 解析失败（material=" + matRaw
                        + "），已跳过");
            }
            return null;
        }

        String geoName = s.getString("geo_name");
        if (geoName == null || geoName.isBlank()) {
            geoName = itemSec.getString("name", id);
        }

        ConfigurationSection supplySec = s.getConfigurationSection("supply");
        if (supplySec == null) {
            TT.log("geo_resources.yml " + id + ": 缺少必填的 supply 段，已跳过");
            return null;
        }
        Map<String, Supply> supply = parseSupply(supplySec);
        if (supply.isEmpty()) {
            TT.log("geo_resources.yml " + id + ": supply 全是 0，探测器永远探不到它");
        }

        int[] dropRange = parseDropAmount(s.getString("drop_amount", "1"));

        return new GeoResource(
                id,
                s.getString("item_group", ""),
                colorize(geoName),
                display,
                Math.max(0, s.getInt("max_deviation", 0)),
                s.getBoolean("obtain_from_geo_miner", true),
                supply,
                s.getString("drop_from"),
                Math.max(1, Math.min(100, s.getInt("drop_chance", 100))),
                dropRange[0], dropRange[1],
                s.getString("recipe_type", ""),
                parseRecipe(s.getConfigurationSection("recipe")));
    }

    /**
     * 解析 supply 段。每个维度可以是「数字」（= others 的数量）或「三档子段」。
     */
    private static Map<String, Supply> parseSupply(ConfigurationSection supplySec) {
        Map<String, Supply> out = new LinkedHashMap<>();
        for (String world : new String[]{"normal", "nether", "the_end"}) {
            if (!supplySec.isSet(world)) continue;

            // 形式 1：数字简写 = 该维度「所有群系档位」都是这个值
            //（写 normal: 1200 就表示平原/海洋/其它都是 1200，即「无群系要求」）
            Object raw = supplySec.get(world);
            if (raw instanceof Number n) {
                int v = Math.max(0, n.intValue());
                out.put(world, new Supply(v, v, v));
                continue;
            }
            // 形式 2：三档子段
            ConfigurationSection sub = supplySec.getConfigurationSection(world);
            if (sub == null) continue;
            out.put(world, new Supply(
                    Math.max(0, sub.getInt("plains", 0)),
                    Math.max(0, sub.getInt("ocean", 0)),
                    Math.max(0, sub.getInt("others", 0))));
        }
        return out;
    }

    /**
     * 解析 {@code recipe} 段为「槽位 → 物品标识」。
     *
     * <p>刻意<b>不</b>在这里构建 ItemStack：资源定义允许引用尚未注册的物品
     * （比如开凿者还没做完时先写 {@code Tr_kzz}），构建会失败从而拖垮整条资源。
     * 真正的配方物品由使用方在需要时自己解析。</p>
     *
     * @return 槽位 → {@code "sf:物品id"} 或 {@code "mc:材质名"}
     */
    private static Map<String, String> parseRecipe(ConfigurationSection sec) {
        Map<String, String> out = new LinkedHashMap<>();
        if (sec == null) return out;
        for (String slot : sec.getKeys(false)) {
            ConfigurationSection item = sec.getConfigurationSection(slot);
            if (item == null) continue;
            String type = item.getString("material_type", "mc");
            String mat = item.getString("material", "");
            if (mat.isEmpty()) continue;
            out.put(slot, ("slimefun".equalsIgnoreCase(type) ? "sf:" : "mc:") + mat);
        }
        return out;
    }

    /** 解析 {@code drop_amount: 3-5} / {@code 1}；返回 {min, max}。 */
    private static int[] parseDropAmount(String raw) {
        if (raw == null || raw.isBlank()) return new int[]{1, 1};
        String s = raw.trim();
        int dash = s.indexOf('-');
        try {
            if (dash > 0) {
                int lo = Integer.parseInt(s.substring(0, dash).trim());
                int hi = Integer.parseInt(s.substring(dash + 1).trim());
                if (hi < lo) {
                    int t = lo;
                    lo = hi;
                    hi = t;
                }
                return new int[]{Math.max(1, lo), Math.max(1, hi)};
            }
            int v = Math.max(1, Integer.parseInt(s));
            return new int[]{v, v};
        } catch (NumberFormatException e) {
            return new int[]{1, 1};
        }
    }

    /** 把 {@code &} 颜色码转成原版串（geo_name 常写成 &a 风格）。 */
    private static String colorize(String s) {
        return org.bukkit.ChatColor.translateAlternateColorCodes('&', s);
    }

    /** 诊断用：supply 的一行描述。 */
    public String describeSupply() {
        StringBuilder sb = new StringBuilder();
        for (String w : new String[]{"normal", "nether", "the_end"}) {
            Supply s = supply.get(w);
            if (s == null || s.isZero()) continue;
            if (sb.length() > 0) sb.append(" §7| ");
            sb.append("§7").append(w).append("§8:");
            if (s.plains() > 0) sb.append(" §fP").append(s.plains());
            if (s.ocean() > 0) sb.append(" §fO").append(s.ocean());
            if (s.others() > 0) sb.append(" §f*").append(s.others());
        }
        return sb.length() == 0 ? "§7（无）" : sb.toString();
    }

    /** 展示名（已带颜色）。 */
    public String name() {
        return geoName;
    }

    /** 兼容旧调用：拿材质（可能为 null，粘液物品没有 Material）。 */
    public Material materialOrNull() {
        return display == null ? null : display.getType();
    }
}
