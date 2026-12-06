package com.tangran.tangrantech.load;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.groups.TTButtonGroup;
import com.tangran.tangrantech.groups.TTNestedGroup;
import com.tangran.tangrantech.groups.TTNestedSubGroup;
import com.tangran.tangrantech.groups.TTSubItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.core.guide.SlimefunGuide;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

/**
 * 加载 groups.yml：nested / sub / button / seasonal。
 *
 * <h2>渲染口径（实机截图对照后重写，对齐 RSC）</h2>
 * <p>RSC 的父组页面是<b>自绘</b>的：全部子项按 {@code tier} 摆进 54 格页面
 * （{@code slot = tier-1 - 54×页号}，超页翻页），装饰按钮就是页面里的间隔条，
 * 功能按钮点击执行 {@code actions}——原生 NestedItemGroup 页面画不了这些。
 * 因此本 loader：</p>
 * <ul>
 *   <li>{@code type: nested} → {@link TTNestedGroup}（自绘父页面，主界面唯一入口）；</li>
 *   <li>{@code type: sub} / {@code seasonal} / 其它带 parent 的 → {@link TTSubItemGroup}
 *       （挂父组、主界面隐藏；点击由父页面分发 {@code SlimefunGuide.openItemGroup}）；</li>
 *   <li>{@code type: button}：<b>不再注册为独立物品组</b>（那会平铺到主界面）——
 *       改为父页面里的一个条目，点击执行 {@code actions}（{@code TTButtonGroup.runActions}）；
 *       无 actions 的纯装饰按钮就是页面里的间隔条原样画出；</li>
 *   <li>展示物品解析失败一律用兜底物品补位，<b>绝不跳过</b>——否则 tier 槽位错位、
 *       子分类退化为普通组平铺主界面（实机两轮回归的教训）。</li>
 * </ul>
 */
public final class GroupLoader {

    private GroupLoader() {}

    public static void load() {
        YamlConfiguration y = Yaml.loadResource(TT.plugin, "groups.yml");

        // 预扫描：哪些 key 被人拿来当 parent（决定它必须是「目录型」还是「能挂物品型」）
        Set<String> usedAsParent = new HashSet<>();
        for (String key : y.getKeys(false)) {
            ConfigurationSection s = y.getConfigurationSection(key);
            if (s == null) continue;
            String parent = s.getString("parent");
            if (parent != null && !parent.isBlank()) usedAsParent.add(parent.toLowerCase(Locale.ROOT));
        }

        // 各组的物品数（扫所有可能带 item_group 的内容表），用于「空叶子子分类」告警
        Map<String, Integer> itemCounts = countItemsPerGroup();

        // 第一遍：nested 根组（自绘父页面）
        //  hosts 里放「能装页面条目」的宿主：根组 + 目录型 sub（都可以 addEntry）
        Map<String, TTNestedGroup> hosts = new HashMap<>();
        Set<String> rootKeys = new HashSet<>();
        for (String key : y.getKeys(false)) {
            try {
                ConfigurationSection s = y.getConfigurationSection(key);
                if (s == null) continue;
                String type = s.getString("type", "normal").toLowerCase(Locale.ROOT);
                if (!type.equals("nested") && !type.equals("parent")) continue;
                String lower = key.toLowerCase(Locale.ROOT);
                hosts.put(lower, registerNested(key, s));
                rootKeys.add(lower);
            } catch (Exception e) {
                TT.log("groups " + key + " 注册失败，跳过: " + e);
            }
        }

        // 第二遍：多趟建子项（支持 sub → sub → sub 任意深度）
        //  第 n 趟只处理「parent 已经建好」的条目，直到没有进展
        List<String> pending = new ArrayList<>();
        for (String key : y.getKeys(false)) {
            ConfigurationSection s = y.getConfigurationSection(key);
            if (s == null) continue;
            String type = s.getString("type", "normal").toLowerCase(Locale.ROOT);
            if (type.equals("nested") || type.equals("parent")) continue;
            pending.add(key);
        }

        int subs = 0, buttons = 0, decorations = 0, dirs = 0;
        int guard = 0;
        while (!pending.isEmpty() && guard++ < 16) {
            boolean progress = false;
            Iterator<String> it = pending.iterator();
            while (it.hasNext()) {
                String key = it.next();
                ConfigurationSection s = y.getConfigurationSection(key);
                if (s == null) {
                    it.remove();
                    progress = true;
                    continue;
                }
                String type = s.getString("type", "normal").toLowerCase(Locale.ROOT);

                String parentId = s.getString("parent");
                if (parentId == null || parentId.isBlank()) {
                    // 没有父组的组：按普通组注册（不会进自绘页面）
                    registerStandalone(key, s, type);
                    it.remove();
                    progress = true;
                    continue;
                }

                String parentLower = parentId.toLowerCase(Locale.ROOT);
                TTNestedGroup host = hosts.get(parentLower);
                if (host == null) {
                    // parent 存在但还没建出来（多层嵌套时的依赖顺序）→ 留到下一趟
                    if (y.getKeys(false).stream().anyMatch(k -> k.equalsIgnoreCase(parentId))) continue;
                    // parent 根本不存在 → 兜底成普通组
                    registerStandalone(key, s, type);
                    it.remove();
                    progress = true;
                    continue;
                }

                try {
                    int tier = s.getInt("tier", 3);
                    ItemStack display = Read.item(s.getConfigurationSection("item"), false);
                    if (display == null) {
                        TT.log("groups " + key + ": 展示物品解析失败，用兜底物品补位（保证 tier 槽位不空）");
                        display = TTNestedGroup.fallbackDisplay(key);
                    }
                    String lower = key.toLowerCase(Locale.ROOT);

                    if (type.equals("button")) {
                        List<String> actions = s.getStringList("actions");
                        if (actions == null || actions.isEmpty()) {
                            // 纯装饰按钮：RSC 页面里的间隔条，原样画出、点击无效
                            host.addEntry(tier, display, null);
                            decorations++;
                        } else {
                            host.addEntry(tier, display, (p, profile, mode) ->
                                    TTButtonGroup.runActions(p, profile, mode, key, actions));
                            buttons++;
                        }
                        // 按钮也进 TT.groups：open_itemgroup 动作可能以它为目标
                        TT.groups.put(lower, new TTButtonGroup(nsKey(key), display, tier, actions));
                        it.remove();
                        progress = true;
                        continue;
                    }

                    // sub / seasonal / normal —— 看它是不是「下一层的父级」
                    if (usedAsParent.contains(lower)) {
                        // 目录型：能继续装子入口（代价：不能挂物品，见 TTNestedSubGroup 注释）
                        TTNestedSubGroup dir =
                                new TTNestedSubGroup(nsKey(key), display, tier, pageTitle());
                        dir.register(TT.plugin);
                        TT.groups.put(lower, dir);
                        hosts.put(lower, dir);          // 它自己也能当父，支持任意深度
                        host.addEntry(tier, display, (p, profile, mode) ->
                                SlimefunGuide.openItemGroup(profile, dir, mode, 1));
                        dirs++;
                        warnIfItemsAttached(key);
                    } else {
                        // 叶子型：挂 Slimefun 原生物品列表（items.yml 的 item_group 指向它）
                        TTSubItemGroup g = new TTSubItemGroup(nsKey(key), host, display, tier);
                        g.register(TT.plugin);
                        TT.groups.put(lower, g);
                        host.addEntry(tier, display, (p, profile, mode) ->
                                SlimefunGuide.openItemGroup(profile, g, mode, 1));
                        subs++;
                        int itemCount = itemCounts.getOrDefault(lower, 0);
                        if (itemCount == 0) {
                            TT.log("groups " + key + "：入口照常显示，但 items.yml / machines.yml 里"
                                    + "没有物品把 item_group 指向它，点进去是空页面"
                                    + "（若这是有意留的占位可忽略）");
                        }
                    }
                    it.remove();
                    progress = true;
                } catch (Exception e) {
                    TT.log("groups " + key + " 注册失败，跳过: " + e);
                    it.remove();
                    progress = true;
                }
            }
            if (!progress) break;
        }

        // 剩下的 = parent 形成环 / 指向自己不存在的 id
        for (String key : pending) {
            String parent = y.getString(key + ".parent", "?");
            TT.log("groups " + key + " 的 parent「" + parent + "」无法解析（循环引用或拼写错误），已跳过");
        }

        TT.plugin.getLogger().info("groups.yml: 根组 " + rootKeys.size()
                + "，子分类 " + subs + "，目录型子分类 " + dirs + "，功能按钮 " + buttons
                + "，装饰按钮 " + decorations);
    }

    /**
     * 统计每组的物品数（{@code item_group} 被多少个条目引用）。
     *
     * <p>GroupLoader 跑在 ItemsLoader 之前，所以只能扫 yml，不能反查 Slimefun 注册表。
     * 文件缺失时 {@code Yaml.loadResource} 返回空配置，不会炸。</p>
     */
    private static Map<String, Integer> countItemsPerGroup() {
        Map<String, Integer> counts = new HashMap<>();
        String[] files = {
                "items.yml", "machines.yml", "super_multi_block_machines.yml",
                "mb_machines.yml", "template_machines.yml", "recipe_machines.yml",
                "mat_generators.yml", "generators.yml"};
        for (String file : files) {
            try {
                YamlConfiguration y = Yaml.loadResource(TT.plugin, file);
                if (y == null) continue;
                for (String id : y.getKeys(false)) {
                    ConfigurationSection s = y.getConfigurationSection(id);
                    if (s == null) continue;
                    String grp = s.getString("item_group");
                    if (grp == null || grp.isBlank()) continue;
                    counts.merge(grp.toLowerCase(Locale.ROOT), 1, Integer::sum);
                }
            } catch (Throwable t) {
                TT.log("统计 " + file + " 的物品归属失败: " + t);
            }
        }
        return counts;
    }

    /**
     * 目录型子分类挂不了物品时会静默丢物品 —— 启动时主动查 items.yml 并告警。
     *
     * <p>{@code FlexItemGroup#add} 直接抛 {@code UnsupportedOperationException}，
     * 一旦有物品的 {@code item_group} 指向目录型组，那个物品注册就会失败。
     * 这种配置在 Slimefun 框架层面无解，只能拆成两个组。</p>
     */
    private static void warnIfItemsAttached(String groupKey) {
        try {
            YamlConfiguration items = Yaml.loadResource(TT.plugin, "items.yml");
            List<String> hit = new ArrayList<>();
            for (String id : items.getKeys(false)) {
                ConfigurationSection s = items.getConfigurationSection(id);
                if (s == null) continue;
                String grp = s.getString("item_group");
                if (grp != null && grp.equalsIgnoreCase(groupKey)) hit.add(id);
            }
            if (!hit.isEmpty()) {
                TT.log("groups " + groupKey + " 被当作父级（目录型，不能挂物品），"
                        + "但 items.yml 里有 " + hit.size() + " 个物品指向它: "
                        + String.join(", ", hit.subList(0, Math.min(5, hit.size())))
                        + (hit.size() > 5 ? " …" : "")
                        + " —— 这些物品会注册失败，请把 item_group 改成它的某个叶子子分类");
            }
        } catch (Throwable t) {
            TT.log("检查 " + groupKey + " 的物品归属失败: " + t);
        }
    }

    /** 根组：自绘父页面（展示物品解析失败也强制注册，防子分类平铺）。 */
    private static TTNestedGroup registerNested(String key, ConfigurationSection s) {
        ItemStack display = Read.item(s.getConfigurationSection("item"), false);
        if (display == null) {
            TT.log("groups " + key + ": 展示物品解析失败，用兜底物品注册根组");
            display = TTNestedGroup.fallbackDisplay(key);
        }
        int tier = s.getInt("tier", 0);
        TTNestedGroup g = new TTNestedGroup(nsKey(key), display, tier, pageTitle());
        g.register(TT.plugin);
        TT.groups.put(key.toLowerCase(Locale.ROOT), g);
        return g;
    }

    /** 页面标题（对齐 RSC：用指南主标题本地化）。 */
    private static String pageTitle() {
        try {
            return Slimefun.getLocalization().getMessage("guide.title.main");
        } catch (Throwable ignored) {
            return "§d§l糖然科技";
        }
    }

    /** 没有 nested 父组的组：按普通组注册（进指南主界面，RSC 语义一致）。 */
    private static void registerStandalone(String key, ConfigurationSection s, String type) {
        ItemStack display = Read.item(s.getConfigurationSection("item"), false);
        if (display == null) {
            TT.log("groups " + key + ": 展示物品解析失败，已跳过");
            return;
        }
        int tier = s.getInt("tier", 3);
        ItemGroup g = new ItemGroup(nsKey(key), display, tier);
        g.register(TT.plugin);
        TT.groups.put(key.toLowerCase(Locale.ROOT), g);
    }

    private static NamespacedKey nsKey(String key) {
        return new NamespacedKey(TT.plugin, key.toLowerCase(Locale.ROOT));
    }
}
