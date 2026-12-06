package com.tangran.tangrantech.load;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.machines.MenuDef;
import com.tangran.tangrantech.util.Colors;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

/** 加载 menus.yml → {@link TT#menus}（供机器取 GUI 布局）。支持 slots 单槽与 a-b 区间写法。 */
public final class MenusLoader {

    private MenusLoader() {}

    /** 菜单复用键：写了它就整段继承目标菜单（本段里的同名字段覆盖目标）。 */
    private static final String[] USE_KEYS = {"use", "extends", "alias"};

    public static void load() {
        YamlConfiguration y = Yaml.loadResource(TT.plugin, "menus.yml");
        int ok = 0;
        for (String id : y.getKeys(false)) {
            ConfigurationSection s = y.getConfigurationSection(id);
            if (s == null) continue;
            try {
                // 菜单复用：use/extends/alias 指向另一个菜单 id，整段继承后再用本段覆盖。
                // 被引用的菜单可以先定义也可以后定义（每次都从 yml 现查，不看遍历顺序）。
                s = flatten(y, id, s, new java.util.HashSet<>());
                MenuDef menu = new MenuDef(id, Colors.c(s.getString("title", id)));
                int size = s.getInt("size", -1);
                if (size > 0) menu.size = size;
                ConfigurationSection slots = s.getConfigurationSection("slots");
                if (slots != null) {
                    for (String key : slots.getKeys(false)) {
                        ConfigurationSection slotSec = slots.getConfigurationSection(key);
                        if (slotSec == null) continue;
                        ItemStack item = Read.item(slotSec, false);
                        boolean isProgress = slotSec.getBoolean("progressbar", false)
                                || slotSec.isConfigurationSection("progressbar");
                        for (int slot : parseSlots(key)) {
                            if (item != null) menu.items.put(slot, item);
                            if (isProgress) {
                                menu.progressSlot = slot;
                                menu.progressItem = item;
                                menu.progressFromConfig = true;
                            }
                        }
                    }
                }
                // ★ 键统一大写：全部机器加载器（RecipeMachines/Machines/TemplateMachines/
                // Generators/MaterialGenerators/SuperMultiBlockMachines + ScriptMachineItem
                // 共 8 处）都按大写 id 取菜单，而 yml 键是混合大小写（Tr_xxx）——原先按原样
                // 存，所有机器的 menu 一律查空（GUI 无装饰、进度槽失效），并暴露了
                // constructMenu「无装饰 → 预设只有 27 格」的隐患：输出槽 ≥27 的机器
                // （Tr_cjzryhj）在 fitAll 取输出槽时数组越界（实机 2026-10-25 报错）。
                TT.menus.put(TT.upper(id), menu);
                ok++;
            } catch (Exception e) {
                TT.log("menus.yml " + id + " 失败: " + e);
            }
        }
        TT.plugin.getLogger().info("menus.yml: 注册 " + ok);
    }

    /**
     * 把 {@code use/extends/alias} 指向的父菜单<b>摊平</b>进本段。
     *
     * <p>规则与 CSS 继承类似：父段的键先铺开，本段同名的键覆盖它。
     * 支持多级继承（A use B、B use C），带环检测 —— 成环时打日志并返回本段原样，
     * 不抛异常（否则整个 menus.yml 加载会中断，所有机器的界面一起失效）。</p>
     *
     * @param root  整份 menus.yml（父菜单从它现查，所以定义顺序无所谓）
     * @param path  当前继承链（环检测）
     */
    private static ConfigurationSection flatten(YamlConfiguration root, String id,
                                                ConfigurationSection self, java.util.Set<String> path) {
        String parentId = null;
        for (String key : USE_KEYS) {
            String v = self.getString(key);
            if (v != null && !v.isBlank()) {
                parentId = v.trim();
                break;
            }
        }
        if (parentId == null) return self;

        if (!path.add(id.toLowerCase(java.util.Locale.ROOT))) {
            TT.log("menus.yml " + id + " 的 use 链成环（" + path + "），已忽略继承");
            return self;
        }
        ConfigurationSection parent = root.getConfigurationSection(parentId);
        if (parent == null) {
            TT.log("menus.yml " + id + " 引用了不存在的菜单: " + parentId + "，已忽略继承");
            return self;
        }
        parent = flatten(root, parentId, parent, path);

        // 合并：父段铺底，本段覆盖
        java.util.Map<String, Object> merged = new java.util.LinkedHashMap<>(parent.getValues(true));
        // 本段只取「非 use 键」的顶层值覆盖
        for (String key : self.getKeys(false)) {
            boolean isUse = false;
            for (String u : USE_KEYS) {
                if (u.equalsIgnoreCase(key)) { isUse = true; break; }
            }
            if (isUse) continue;
            merged.put(key, self.get(key));
        }

        // 用内存 section 承载合并结果
        YamlConfiguration holder = new YamlConfiguration();
        for (java.util.Map.Entry<String, Object> e : merged.entrySet()) {
            holder.set(e.getKey(), e.getValue());
        }
        return holder;
    }

    /** 解析槽位键：单值 "6" 或区间 "10-17"。非法/反转/越界（>53）返回空数组（仅跳过该槽）。 */
    private static int[] parseSlots(String key) {
        key = key.trim();
        int dash = key.indexOf('-');
        if (dash > 0) {
            try {
                int lo = Integer.parseInt(key.substring(0, dash));
                int hi = Integer.parseInt(key.substring(dash + 1));
                if (lo >= 0 && hi < 54 && hi >= lo) {
                    int[] out = new int[hi - lo + 1];
                for (int i = 0; i < out.length; i++) out[i] = lo + i;
                return out;
            }
            } catch (NumberFormatException ignored) { }
        }
        try {
            int v = Integer.parseInt(key);
            return (v >= 0 && v < 54) ? new int[] { v } : new int[0];
        } catch (NumberFormatException e) {
            return new int[0];
        }
    }
}
