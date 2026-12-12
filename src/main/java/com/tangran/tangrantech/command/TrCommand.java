package com.tangran.tangrantech.command;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.load.MissingItems;
import com.tangran.tangrantech.load.Read;
import com.tangran.tangrantech.load.Yaml;
import com.tangran.tangrantech.native_scripts.daofa.AscensionPathScript;
import com.tangran.tangrantech.native_scripts.daofa.HeavenCurrencyScript;
import com.tangran.tangrantech.native_scripts.daofa.LifeshopCatalog;
import com.tangran.tangrantech.native_scripts.daofa.LifeshopScript;
import com.tangran.tangrantech.native_scripts.daofa.PillsScript;
import com.tangran.tangrantech.native_scripts.daofa.PlayerAssets;
import com.tangran.tangrantech.native_scripts.daofa.QuestsScript;
import com.tangran.tangrantech.native_scripts.daofa.RealmScript;
import com.tangran.tangrantech.util.AddonPaths;
import com.tangran.tangrantech.util.Json;
import com.tangran.tangrantech.util.Perms;
import com.tangran.tangrantech.util.Stacks;
import com.tangran.tangrantech.util.Store;
import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * {@code /tr} —— 糖然科技管理指令。
 *
 * <h2>子命令</h2>
 * <table border="1">
 *   <caption>子命令表</caption>
 *   <tr><th>子命令</th><th>权限</th><th>作用</th></tr>
 *   <tr><td>{@code help}</td><td>无</td><td>列出你有权使用的子命令</td></tr>
 *   <tr><td>{@code import}</td><td>{@code tangrantech.command.import}</td><td>把 RSC 版玩家数据导入 SQLite（默认预览）</td></tr>
 *   <tr><td>{@code reload}</td><td>{@code tangrantech.admin}</td><td>清空运行期缓存（Yaml / 皮肤贴图 / 外观索引）并报告 jar 状态</td></tr>
 * </table>
 *
 * <h2>为什么没有「热重载物品」</h2>
 * <p>三条硬限制，不是没实现：</p>
 * <ol>
 *   <li>Slimefun 的物品注册<b>不可撤销</b>：{@code SlimefunItem.register()} 开头就
 *       {@code getById(itemID)} 查重，已存在直接拒绝，没有 unregister API。所以重新
 *       {@code loadAll()} 无法更新物品定义，只会被 Slimefun 挡回来。</li>
 *   <li>JVM 无法卸载已加载的类：换掉 jar 上的 {@code .class} 也不会重新加载，
 *       改 Java 代码只能重启。</li>
 *   <li>content/*.yml 被打进 jar 根目录（{@code getResource}），改它同样要重新构建。</li>
 * </ol>
 * <p>所以这个插件里「重载」只能清掉<b>运行期缓存</b>；物品 / 配方 / Java 代码的改动
 * 必须重启服务器才生效。</p>
 */
public final class TrCommand implements CommandExecutor, TabCompleter, org.bukkit.event.Listener {

    /** RSC 插件目录名（实测拼写是 RykenSlimefunCustomizer，带 fun；旧拼写兜底）。 */
    private static final String RSC_PLUGIN = "RykenSlimefunCustomizer";

    /** RSC 插件目录的旧拼写兜底。 */
    private static final String RSC_PLUGIN_ALT = "RykenSlimeCustomizer";

    /** RSC 数据在插件目录下的相对路径。 */
    private static final String RSC_DATA = "addon_configs/糖然科技";

    /** 子命令 → 所需权限节点；{@code null} = 不需要权限。 */
    private static String subPerm(String sub) {
        if (sub == null) return null;
        return switch (sub.toLowerCase(Locale.ROOT)) {
            case "import" -> Perms.NODE_IMPORT;
            case "reload", "give", "set", "zkhct", "storage" -> Perms.NODE_ADMIN;
            default -> null;                       // help / sell / account 等公开子命令
        };
    }

    /** 全部子命令（顺序即 tab 补全顺序）。 */
    private static final String[] SUBS = {"help", "bind", "account", "sell", "buy", "give", "set",
            "zkhct", "storage", "import", "reload"};

    /** 九种异火 id（异火权限的写入单位）。 */
    private static final String[] YANHUO_IDS = {
            "TR_YH01", "TR_YH02", "TR_YH03", "TR_YH04", "TR_YH05",
            "TR_YH06", "TR_YH07", "TR_YH08", "TR_YH09"};

    /** 未解锁交易权限时的提示（颜色按需求指定：暗红→白→暗红）。 */
    private static final String LOCK_MSG = "§4§l请手持问天玉碟输入§f§l/tr bind§4§l解锁权限";

    /**
     * 候选源目录（按优先级）：
     * <ol>
     *   <li>{@code plugins/RykenSlimefunCustomizer/addon_configs/糖然科技} —— RSC 装在本服时的标准位置；</li>
     *   <li>{@code plugins/RykenSlimeCustomizer/addon_configs/糖然科技} —— 旧拼写兜底；</li>
     *   <li>{@code plugins/TangranTech/addon_configs/糖然科技} —— 本插件自己的旧数据目录
     *       （把 RSC 数据拷进来也行，但注意启动自动导入读的也是这里）；</li>
     *   <li>{@code plugins/糖然科技} —— 把 RSC 数据整个文件夹直接丢进 plugins 的情形。</li>
     * </ol>
     * 第一个存在的胜出。
     */
    private static List<File> sourceCandidates() {
        List<File> out = new ArrayList<>();
        File plugins = TT.plugin() == null ? null : TT.plugin().getDataFolder().getParentFile();
        if (plugins != null) {
            out.add(new File(plugins, RSC_PLUGIN + "/" + RSC_DATA));
            out.add(new File(plugins, RSC_PLUGIN_ALT + "/" + RSC_DATA));
            out.add(new File(plugins, "TangranTech/" + RSC_DATA));
            out.add(new File(plugins, "糖然科技"));
        }
        return out;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            help(sender, label);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        // 未知子命令：不报错，直接给帮助（避免手滑就被骂）
        if ("help".equals(sub)) {
            help(sender, label);
            return true;
        }
        if (!checkSubPerm(sender, sub)) return true;
        switch (sub) {
            case "bind" -> {
                return doBind(sender);
            }
            case "account" -> {
                return doAccount(sender);
            }
            case "sell" -> {
                return doSell(sender, label, args);
            }
            case "buy" -> {
                return doBuy(sender, label, args);
            }
            case "give" -> {
                return doGive(sender, label, args);
            }
            case "set" -> {
                return doSet(sender, label, args);
            }
            case "zkhct" -> {
                return doZkhct(sender, label, args);
            }
            case "storage" -> {
                return doStorage(sender, label, args);
            }
            case "import" -> {
                return importData(sender, label, args);
            }
            case "reload" -> {
                return doReload(sender, label);
            }
            default -> {
                help(sender, label);
                return true;
            }
        }
    }

    // ==================================================================
    // 交易权限（/tr bind 解锁 /tr sell 与 /tr account）
    // ==================================================================

    /** 是否已解锁：权限节点 或 库里的 tradeUnlocked 标记，任一成立即可。 */
    private static boolean isTradeUnlocked(Player player) {
        if (player == null) return false;
        if (Perms.has(player, Perms.NODE_TRADE)) return true;
        return PlayerAssets.tradeUnlocked(player.getName());
    }

    /** 手持物是不是问天玉碟。 */
    private static boolean isCard(ItemStack stack) {
        if (stack == null || stack.getType().isAir()) return false;
        String id = TT.sfIdOf(stack);
        return id != null && PlayerAssets.CARD_ID.equalsIgnoreCase(id);
    }

    /**
     * 交易类子命令的准入闸门。
     *
     * <p>未解锁 → 提示「请手持问天玉碟输入 /tr bind 解锁权限」并拦下；
     * 控制台执行 → 直接说明只能在游戏内用（这些指令都依赖「你是谁」）。</p>
     */
    private boolean requireTradeUnlocked(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("§c这个子命令只能在游戏里执行（需要知道自己是谁）。");
            return false;
        }
        if (isTradeUnlocked(player)) return true;
        player.sendMessage(LOCK_MSG);
        return false;
    }

    // ==================================================================
    // bind —— 消耗一块手持的问天玉碟，永久解锁 sell / account
    // ==================================================================

    private boolean doBind(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("§c这个子命令只能在游戏里执行（要扣你手持的玉碟）。");
            return true;
        }
        String name = player.getName();

        // 已解锁：不再扣任何东西
        if (isTradeUnlocked(player)) {
            player.sendMessage("§e§l您已绑定问天玉碟!");
            return true;
        }

        // 未解锁：必须手持玉碟
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (!isCard(hand)) {
            player.sendMessage(LOCK_MSG);
            return true;
        }

        // 扣除一块（堆叠只剩 1 个就直接清空主手）
        int amount = hand.getAmount();
        if (amount > 1) {
            hand.setAmount(amount - 1);
        } else {
            player.getInventory().setItemInMainHand(null);
        }

        // 解锁：写库（存档为准）+ 发权限节点（服主可回收/补发）
        PlayerAssets.setTradeUnlocked(name, true);
        Perms.grant(player, Perms.NODE_TRADE, true);

        try {
            player.playSound(player.getLocation(), "entity.player.levelup", 0.7f, 1.2f);
        } catch (Throwable ignored) {
            // 音效失败不影响解锁
        }
        player.sendMessage("§a§l已消耗 1 块问天玉碟，解锁 §f§l/tr sell §a§l与 §f§l/tr account§a§l！");
        player.sendMessage("§7余额以数据库为准；玉碟不再需要放在背包里。");
        return true;
    }

    // ==================================================================
    // account —— 查看自己的道源 / 功德
    // ==================================================================

    private boolean doAccount(CommandSender sender) {
        if (!requireTradeUnlocked(sender)) return true;
        HeavenCurrencyScript.sendAccountMessage((Player) sender);
        return true;
    }

    // ==================================================================
    // sell —— 出售背包里的可兑换材料
    // ==================================================================

    private boolean doSell(CommandSender sender, String label, String[] args) {
        if (!requireTradeUnlocked(sender)) return true;
        Player player = (Player) sender;
        String filter = args.length > 1 ? args[1] : "all";
        if (args.length > 2) {
            sender.sendMessage("§c用法：§f/" + label + " sell [all|sfid]");
            return true;
        }
        // 指定了 sfid 但表里没有 → 直接说清楚，别让玩家以为卖成功了
        if (!"all".equalsIgnoreCase(filter)
                && !HeavenCurrencyScript.isSellableId(filter)
                && !HeavenCurrencyScript.isSellableId(filter.toUpperCase(Locale.ROOT))) {
            sender.sendMessage("§c§f" + filter + "§c 不是可兑换的物品。");
            sender.sendMessage("§7用 §f/" + label + " sell §7按 Tab 看可出售清单，或 §f/" + label
                    + " sell all §7全部出售。");
            return true;
        }
        HeavenCurrencyScript.sendSellMessage(player, HeavenCurrencyScript.sell(player, filter));
        return true;
    }

    // ==================================================================
    // buy —— 打开浮生当铺 / 直接买某个商品
    // ==================================================================

    private boolean doBuy(CommandSender sender, String label, String[] args) {
        if (!requireTradeUnlocked(sender)) return true;
        Player player = (Player) sender;

        // /tr buy → 打开主界面
        if (args.length == 1) {
            LifeshopScript.openShop(player);
            return true;
        }
        if (args.length > 3) {
            sender.sendMessage("§c用法：§f/" + label + " buy §7（打开界面）");
            sender.sendMessage("§7　　　§f/" + label + " buy <id|中文名> [数量]");
            return true;
        }

        String key = args[1];
        LifeshopCatalog.Def def = LifeshopCatalog.find(key);
        if (def == null) {
            sender.sendMessage("§c没有找到商品：§f" + key);
            sender.sendMessage("§7用 §f/" + label + " buy §7按 Tab 列可用 id，"
                    + "或直接打中文名（如 §f钻石§7 / §f太虚枢机§7）。");
            return true;
        }

        int amount = 1;
        if (args.length == 3) {
            try {
                amount = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                sender.sendMessage("§c数量必须是正整数：§f" + args[2]);
                return true;
            }
            if (amount <= 0) {
                sender.sendMessage("§c数量必须大于 0。");
                return true;
            }
        }
        LifeshopScript.buyDirect(player, def, amount);
        return true;
    }

    // ==================================================================
    // 管理指令公共件（give / set）
    // ==================================================================

    /** 控制台天然放行；玩家需要 OP 或 tangrantech.admin。 */
    private static boolean isAdmin(CommandSender sender) {
        if (!(sender instanceof Player player)) return true;
        return Perms.admin(player);
    }

    /** 取在线目标玩家；取不到就提示并返回 null。 */
    private static Player targetOrNull(CommandSender sender, String rawName) {
        Player target = Bukkit.getPlayerExact(rawName);
        if (target == null) {
            sender.sendMessage("§c玩家 §f" + rawName + " §c不在线（这些数据要落到在线玩家的存档上）。");
        }
        return target;
    }

    // ==================================================================
    // give —— 给货币数值 / 给丹药实物
    // ==================================================================

    private boolean doGive(CommandSender sender, String label, String[] args) {
        if (!isAdmin(sender)) {
            sender.sendMessage("§c只有管理员能使用这个子命令。");
            return true;
        }
        if (args.length < 4) {
            sender.sendMessage("§6§l/tr give §7（管理）");
            sender.sendMessage("§f/" + label + " give <玩家> huobi <daoyuan|gongde> <数量>");
            sender.sendMessage("§f/" + label + " give <玩家> danyao <丹药id|中文名> <品阶> [数量]");
            sender.sendMessage("§8  品阶：" + String.join(" / ", PillsScript.qualities())
                    + "（默认无暇）");
            return true;
        }
        Player target = targetOrNull(sender, args[1]);
        if (target == null) return true;

        String kind = args[2].toLowerCase(Locale.ROOT);
        switch (kind) {
            case "huobi" -> {
                return giveCurrency(sender, target, args);
            }
            case "danyao" -> {
                return givePill(sender, target, args);
            }
            default -> {
                sender.sendMessage("§cgive 只支持 §fhuobi§c 与 §fdanyao§c；"
                        + "异火 / 丹方 / 升维 / 境界 / 属性 请用 §f/" + label + " set§c。");
                return true;
            }
        }
    }

    /** /tr give <玩家> huobi <daoyuan|gongde> <数量> */
    private boolean giveCurrency(CommandSender sender, Player target, String[] args) {
        if (args.length < 5) {
            sender.sendMessage("§c用法：§f/tr give " + target.getName()
                    + " huobi <daoyuan|gongde> <数量>");
            return true;
        }
        String which = args[3].toLowerCase(Locale.ROOT);
        double amount;
        try {
            amount = Double.parseDouble(args[4]);
        } catch (NumberFormatException e) {
            sender.sendMessage("§c数量必须是数字：§f" + args[4]);
            return true;
        }
        if (amount <= 0) {
            sender.sendMessage("§c数量必须大于 0。");
            return true;
        }
        String name = target.getName();
        try {
            if ("daoyuan".equals(which)) {
                // 道源走字符串 + BigDecimal，避免大额余额被 double 吃掉尾数
                BigDecimal before = new BigDecimal(PlayerAssets.daoyuanExact(name));
                BigDecimal after = before.add(BigDecimal.valueOf(amount));
                PlayerAssets.setDaoyuanExact(name, after.toPlainString());
                PlayerAssets.syncAllCards(target.getInventory(), target.getUniqueId(), name);
                sender.sendMessage("§a已给 §e" + name + " §b" + trim(amount) + "§a 道源 → 当前 §b"
                        + after.toPlainString() + "§a 道源");
                target.sendMessage("§b[道源] 管理员为你增加了 §f" + trim(amount)
                        + "§b 道源，当前 §f" + after.toPlainString() + "§b 道源。");
            } else if ("gongde".equals(which)) {
                double after = PlayerAssets.gongde(name) + amount;
                PlayerAssets.setGongde(name, after);
                PlayerAssets.syncAllCards(target.getInventory(), target.getUniqueId(), name);
                sender.sendMessage("§a已给 §e" + name + " §6" + trim(amount) + "§a 功德 → 当前 §6"
                        + trim(after) + "§a 功德");
                target.sendMessage("§b[道源] 管理员为你增加了 §f" + trim(amount)
                        + "§b 功德，当前 §f" + trim(after) + "§b 功德。");
            } else {
                sender.sendMessage("§c只支持 §fdaoyuan§c 或 §fgongde§c。");
            }
        } catch (Throwable t) {
            TT.log("[tr give] 发放货币失败: " + t);
            sender.sendMessage("§c发放失败：" + t.getMessage());
        }
        return true;
    }

    /** /tr give <玩家> danyao <丹药id|中文名> [品阶] [数量] */
    private boolean givePill(CommandSender sender, Player target, String[] args) {
        if (args.length < 5) {
            sender.sendMessage("§c用法：§f/tr give " + target.getName()
                    + " danyao <丹药id|中文名> <品阶> [数量]");
            sender.sendMessage("§7品阶：§f" + String.join(" / ", PillsScript.qualities())
                    + "§7（不给品阶时默认 §f无暇§7，数量默认 1）");
            return true;
        }

        String pillId = PillsScript.resolvePillId(args[3]);
        if (pillId == null) {
            sender.sendMessage("§c没有这个丹药：§f" + args[3]);
            sender.sendMessage("§7可用：§f" + String.join("、", PillsScript.pillIds())
                    + "§7，或中文名如 §f灵蕴丹§7。");
            return true;
        }

        // 第 5 位可能是品阶，也可能是（旧用法的）数量
        String quality;
        int amount;
        String fourth = args[4];
        boolean fourthIsNumber = fourth.matches("\\d+");

        if (fourthIsNumber) {
            // 兼容旧写法 /tr give p danyao Tr_dy01 5 → 5 颗，默认品阶
            amount = Integer.parseInt(fourth);
            quality = PillsScript.DEFAULT_QUALITY;
            if (args.length >= 6) {
                String q = PillsScript.resolveQuality(args[5]);
                if (q == null) {
                    sender.sendMessage("§c未知品阶：§f" + args[5]);
                    sender.sendMessage("§7品阶：§f" + String.join(" / ", PillsScript.qualities()));
                    return true;
                }
                quality = q;
            }
        } else {
            String q = PillsScript.resolveQuality(fourth);
            if (q == null) {
                sender.sendMessage("§c未知品阶：§f" + fourth);
                sender.sendMessage("§7品阶：§f" + String.join(" / ", PillsScript.qualities())
                        + "§7；数量请写在品阶后面，如 §f/tr give " + target.getName()
                        + " danyao Tr_dy01 无暇 8");
                return true;
            }
            quality = q;
            amount = 1;
            if (args.length >= 6) {
                try {
                    amount = Integer.parseInt(args[5]);
                } catch (NumberFormatException e) {
                    sender.sendMessage("§c数量必须是整数：§f" + args[5]);
                    return true;
                }
            }
        }

        if (amount <= 0) {
            sender.sendMessage("§c数量必须大于 0。");
            return true;
        }

        int left = amount;
        int given = 0;
        while (left > 0) {
            ItemStack stack = PillsScript.createPill(pillId, quality, left);
            if (stack == null) break;
            int n = stack.getAmount();
            Map<Integer, ItemStack> leftover = target.getInventory().addItem(stack);
            int failed = 0;
            for (ItemStack rest : leftover.values()) {
                if (rest != null) failed += rest.getAmount();
            }
            given += n - failed;
            if (failed > 0) break;          // 背包塞不下就停，不掉地上
            left -= n;
        }

        String pillName = PillsScript.pillNameOf(pillId);
        String label = (pillName == null ? pillId : pillName);
        if (given <= 0) {
            sender.sendMessage("§c" + target.getName() + " 的背包已满，没有发放任何丹药。");
            return true;
        }
        sender.sendMessage("§a已给 §e" + target.getName() + " §f" + given + " §a颗 §d" + label
                + " §7（" + quality + "）"
                + (given < amount ? "§7 背包空间不足，只发了 " + given + "/" + amount : ""));
        target.sendMessage("§d[丹药] 管理员给予 §f" + given + " §d颗 §f" + label
                + " §7（" + quality + "）§d。");
        return true;
    }

    // ==================================================================
    // set —— 异火 / 丹方 / 升维之路 / 境界 / 属性
    // ==================================================================

    // ==================================================================
    // /tr zkhct —— 管理终刻合成台配方（可视化删除）
    // ==================================================================

    /** 配方管理界面的持有者，用于识别「这是我们的箱子」。 */
    static final class ZkhctHolder implements org.bukkit.inventory.InventoryHolder {
        private org.bukkit.inventory.Inventory inv;
        void attach(org.bukkit.inventory.Inventory i) { this.inv = i; }
        @Override public org.bukkit.inventory.Inventory getInventory() { return inv; }
    }

    /** 当前打开的配方管理界面（玩家名 → 持有者）。 */
    private static final Map<String, ZkhctHolder> ZKHCT_MENUS = new java.util.concurrent.ConcurrentHashMap<>();

    private static final int ZKHCT_SIZE = 54;
    private static final int ZKHCT_PER_PAGE = 45;
    private static final int ZKHCT_PREV = 45;
    private static final int ZKHCT_INFO = 49;
    private static final int ZKHCT_CLOSE = 53;

    /** 当前页（玩家名 → 页码，0 起）。 */
    private static final Map<String, Integer> ZKHCT_PAGE = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * {@code /tr zkhct} —— 打开可视化删除界面。
     *
     * <p>只列<b>磁盘上</b>的配方（jar 内置的删不掉：它们在插件包内部，
     * 删了下次更新又回来）。点一下配方直接删除：</p>
     *
     * <ol>
     *   <li>删除原文件；</li>
     *   <li>调 {@code FinalCraftingTableScript.invalidateRecipeCache()}，
     *       玩家侧下一次打开终刻合成台立刻看不到它，不用重载插件。</li>
     * </ol>
     */
    private boolean doZkhct(CommandSender sender, String label, String[] args) {
        if (!isAdmin(sender)) {
            sender.sendMessage("§c只有管理员能使用这个子命令。");
            return true;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("§c这个子命令只能在游戏里执行（需要打开界面）。");
            return true;
        }
        openZkhct(player, 0);
        return true;
    }

    /** 扫磁盘上的全部配方文件（主目录 + 备用目录）。 */
    private static List<File> zkhctFiles() {
        List<File> out = new ArrayList<>();
        for (File d : new File[]{AddonPaths.finalCraftRecipeDir(), AddonPaths.finalCraftRecipeAltDir()}) {
            File[] fs = d.isDirectory() ? d.listFiles() : null;
            if (fs == null) continue;
            for (File f : fs) {
                if (f.isFile() && f.getName().endsWith(".json")) out.add(f);
            }
        }
        out.sort(java.util.Comparator.comparing(File::getName));
        return out;
    }

    /** 文件名 → 配方 json（读不出返回 null）。 */
    private static Map<String, Object> zkhctRead(File f) {
        try {
            return Json.parseObject(new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 按配方 json 造一个展示用图标（带 nbt 就还原，否则按 id 现造）。 */
    private static ItemStack zkhctIcon(Map<String, Object> data, String fallbackName) {
        Map<String, Object> r = Json.obj(data, "result");
        if (!r.isEmpty()) {
            // ① 完整组件优先
            String nbt = Json.str(r, "nbt", null);
            if (nbt != null && !nbt.isBlank()) {
                try {
                    ItemStack it = com.tangran.tangrantech.util.ItemNbt.fromBase64(nbt);
                    if (it != null) {
                        it.setAmount(1);
                        return it;
                    }
                } catch (Throwable ignored) {
                    // 退化到 ②
                }
            }
            // ② 按 kind + id 现造
            try {
                String kind = Json.str(r, "kind", "");
                String id = Json.str(r, "id", "");
                if ("sf".equals(kind)) {
                    var sf = io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem.getById(id);
                    if (sf != null && sf.getItem() != null) return sf.getItem().clone();
                } else if (!id.isBlank()) {
                    var mat = org.bukkit.Material.matchMaterial(id);
                    if (mat != null) return new ItemStack(mat);
                }
            } catch (Throwable ignored) {
                // 走 ③
            }
        }
        // ③ 兜底
        ItemStack st = new ItemStack(org.bukkit.Material.PAPER);
        var meta = st.getItemMeta();
        if (meta != null) {
            meta.setDisplayName("§f" + fallbackName);
            st.setItemMeta(meta);
        }
        return st;
    }

    /** 画一格灰玻璃。 */
    private static ItemStack zkhctPane(String name) {
        ItemStack st = new ItemStack(org.bukkit.Material.GRAY_STAINED_GLASS_PANE);
        var meta = st.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name == null ? "§0" : name);
            st.setItemMeta(meta);
        }
        return st;
    }

    /** 打开（或刷新）配方管理界面。 */
    private static void openZkhct(Player player, int page) {
        List<File> files = zkhctFiles();
        int pages = Math.max(1, (files.size() + ZKHCT_PER_PAGE - 1) / ZKHCT_PER_PAGE);
        page = Math.max(0, Math.min(page, pages - 1));
        ZKHCT_PAGE.put(player.getName(), page);

        ZkhctHolder holder = new ZkhctHolder();
        org.bukkit.inventory.Inventory inv = org.bukkit.Bukkit.createInventory(
                holder, ZKHCT_SIZE, net.kyori.adventure.text.serializer.legacy
                        .LegacyComponentSerializer.legacySection()
                        .deserialize(com.tangran.tangrantech.util.Colors.c("§8§l终刻合成台配方 §7删除")));
        holder.attach(inv);

        for (int i = 0; i < ZKHCT_SIZE; i++) inv.setItem(i, zkhctPane("§0"));

        int from = page * ZKHCT_PER_PAGE;
        for (int i = 0; i < ZKHCT_PER_PAGE; i++) {
            int idx = from + i;
            if (idx >= files.size()) break;
            File f = files.get(idx);
            String id = f.getName().substring(0, f.getName().length() - 5);
            Map<String, Object> data = zkhctRead(f);
            int ing = data == null ? 0 : Json.arr(data, "ingredients").size();

            ItemStack icon = zkhctIcon(data, id);
            var meta = icon.getItemMeta();
            if (meta != null) {
                var lore = new ArrayList<net.kyori.adventure.text.Component>();
                List<String> raw = List.of(
                        "§7成品 id：§f" + id,
                        "§7材料：§f" + (data == null ? "§c解析失败" : ing + " 种"),
                        "§8" + f.getName(),
                        "",
                        "§c▶ 点击删除这个配方");
                for (String r : raw) {
                    lore.add(net.kyori.adventure.text.serializer.legacy
                            .LegacyComponentSerializer.legacySection()
                            .deserialize(com.tangran.tangrantech.util.Colors.c(r)));
                }
                meta.lore(lore);
                icon.setItemMeta(meta);
            }
            inv.setItem(i, icon);
        }

        inv.setItem(ZKHCT_PREV, zkhctPane("§e上一页"));
        inv.setItem(ZKHCT_INFO, zkhctPane("§7第 " + (page + 1) + " / " + pages
                + " 页 §8· 共 " + files.size() + " 条"));
        inv.setItem(ZKHCT_CLOSE, zkhctPane("§c关闭"));

        ZKHCT_MENUS.put(player.getName(), holder);
        player.openInventory(inv);
    }

    /**
     * 配方管理界面的点击处理。
     *
     * <p>只做三件事（用户指定）：备份 → 删原文件 → 失效玩家侧缓存。</p>
     */
    @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.NORMAL)
    public void onZkhctClick(org.bukkit.event.inventory.InventoryClickEvent event) {
        try {
            var top = event.getView().getTopInventory();
            if (!(top.getHolder() instanceof ZkhctHolder)) return;
            if (!(event.getWhoClicked() instanceof Player player)) return;
            event.setCancelled(true);

            if (!isAdmin(player)) {
                player.closeInventory();
                return;
            }

            int slot = event.getRawSlot();
            if (slot >= ZKHCT_SIZE) return;

            if (slot == ZKHCT_CLOSE) { player.closeInventory(); return; }
            if (slot == ZKHCT_PREV) {
                openZkhct(player, ZKHCT_PAGE.getOrDefault(player.getName(), 0) - 1);
                return;
            }

            List<File> files = zkhctFiles();
            int page = ZKHCT_PAGE.getOrDefault(player.getName(), 0);
            int idx = page * ZKHCT_PER_PAGE + slot;
            if (idx < 0 || idx >= files.size()) return;

            File f = files.get(idx);
            // ① 删原文件
            if (!f.delete()) {
                player.sendMessage("§c删除失败（文件可能被占用）：§8" + f.getName());
                return;
            }
            // ② 失效玩家侧缓存
            try {
                com.tangran.tangrantech.native_scripts.daofa.FinalCraftingTableScript
                        .invalidateRecipeCache();
            } catch (Throwable ignored) {
                // 脚本未加载时忽略
            }

            player.sendMessage("§a已删除配方：§f" + f.getName());
            TT.log("[终刻合成台] " + player.getName() + " 删除了配方 " + f.getName());

            // 刷新界面（删除后当前页可能空了，openZkhct 内部会裁剪页码）
            openZkhct(player, page);
        } catch (Throwable t) {
            TT.log("[终刻合成台] 配方管理界面点击异常: " + t);
        }
    }

    // ==================================================================
    // /tr storage —— 管理玩家储物空间
    // ==================================================================

    /**
     * 以目标玩家的数据身份打开储物空间，可直接增删物品。
     *
     * <pre>
     *   /tr storage &lt;玩家&gt;
     * </pre>
     *
     * <p>走的是 {@code StorageSpaceScript.openFor}：所有分类 / 洞天福地 / 灵圃 /
     * 果实仓库界面都会读写<b>目标玩家</b>的存档，与他自己操作完全等价，
     * 返回主菜单也会保留身份。</p>
     *
     * <p>目标玩家必须已经开辟过储物空间（存档存在），否则直接提示。</p>
     */
    private boolean doStorage(CommandSender sender, String label, String[] args) {
        if (!isAdmin(sender)) {
            sender.sendMessage("§c只有管理员能使用这个子命令。");
            return true;
        }
        if (!(sender instanceof Player viewer)) {
            sender.sendMessage("§c这个子命令只能在游戏里执行（需要打开界面）。");
            return true;
        }
        if (args.length < 2) {
            sender.sendMessage("§6§l/tr storage §7（管理 · 打开玩家储物空间）");
            sender.sendMessage("§f/" + label + " storage <玩家> §7— 以该玩家的数据打开，可增删物品");
            sender.sendMessage("§8§o目标玩家必须已开辟储物空间。");
            return true;
        }

        String targetName = args[1].trim();
        boolean ok;
        try {
            ok = com.tangran.tangrantech.native_scripts.daofa.StorageSpaceScript
                    .openFor(viewer, targetName);
        } catch (Throwable t) {
            sender.sendMessage("§c打开失败：" + t);
            TT.log("[储物空间] /tr storage 打开失败 target=" + targetName + ": " + t);
            return true;
        }

        if (!ok) {
            sender.sendMessage("§c玩家 §f" + targetName + " §c没有储物空间存档（可能从未开辟过）。");
            return true;
        }
        sender.sendMessage("§7已打开 §f" + targetName + " §7的储物空间 §8（改动直接写入对方存档）");
        return true;
    }

    private boolean doSet(CommandSender sender, String label, String[] args) {
        if (!isAdmin(sender)) {
            sender.sendMessage("§c只有管理员能使用这个子命令。");
            return true;
        }
        if (args.length < 4) {
            sender.sendMessage("§6§l/tr set §7（管理）");
            sender.sendMessage("§f/" + label + " set <玩家> yihuo <异火id|all>");
            sender.sendMessage("§f/" + label + " set <玩家> danfang <丹方id|all>");
            sender.sendMessage("§f/" + label + " set <玩家> stage <第几步>");
            sender.sendMessage("§f/" + label + " set <玩家> jingjie <dandao|xiulian> <等级>");
            sender.sendMessage("§f/" + label + " set <玩家> attr <属性id|名称> <数值>");
            sender.sendMessage("§f/" + label + " set <玩家> tasks <任务id|all> §7— 中章任务进度");
            return true;
        }
        Player target = targetOrNull(sender, args[1]);
        if (target == null) return true;

        String kind = args[2].toLowerCase(Locale.ROOT);
        switch (kind) {
            case "yihuo" -> {
                return setYanhuo(sender, target, args);
            }
            case "danfang" -> {
                return setDanfang(sender, target, args);
            }
            case "stage" -> {
                return setStage(sender, target, args);
            }
            case "jingjie" -> {
                return setJingjie(sender, target, args);
            }
            case "attr" -> {
                return setAttr(sender, target, args);
            }
            case "tasks" -> {
                return setTasks(sender, target, args);
            }
            default -> {
                sender.sendMessage("§c未知分类：§f" + args[2]);
                sender.sendMessage("§7可用：§fyihuo / danfang / stage / jingjie / attr / tasks");
                return true;
            }
        }
    }

    /** /tr set <玩家> yihuo <异火id|all> */
    private boolean setYanhuo(CommandSender sender, Player target, String[] args) {
        String name = target.getName();
        if ("all".equalsIgnoreCase(args[3])) {
            for (String id : YANHUO_IDS) PlayerAssets.addYanhuo(name, id);
            sender.sendMessage("§a已给 §e" + name + " §a全部 " + YANHUO_IDS.length + " 种异火权限。");
            target.sendMessage("§c[异火] 管理员为你解锁了全部异火。");
            return true;
        }
        String id = args[3].toUpperCase(Locale.ROOT);
        boolean known = false;
        for (String y : YANHUO_IDS) {
            if (y.equalsIgnoreCase(id)) {
                known = true;
                break;
            }
        }
        if (!known) {
            sender.sendMessage("§c未知异火 id：§f" + args[3]);
            sender.sendMessage("§7可用：§f" + String.join("、", YANHUO_IDS) + "§7，或 §fall");
            return true;
        }
        PlayerAssets.addYanhuo(name, id);
        sender.sendMessage("§a已给 §e" + name + " §a异火权限 §f" + id);
        target.sendMessage("§c[异火] 管理员为你解锁了异火 §f" + id + "§c。");
        return true;
    }

    /** /tr set <玩家> danfang <丹方id|all> */
    private boolean setDanfang(CommandSender sender, Player target, String[] args) {
        String name = target.getName();
        List<String> ids = PillsScript.pillIds();
        if ("all".equalsIgnoreCase(args[3])) {
            for (String id : ids) PlayerAssets.addDanfang(name, id);
            sender.sendMessage("§a已给 §e" + name + " §a全部 " + ids.size() + " 种丹方权限。");
            target.sendMessage("§d[丹方] 管理员为你解锁了全部丹方。");
            return true;
        }
        String id = PillsScript.resolvePillId(args[3]);
        if (id == null) {
            sender.sendMessage("§c未知丹方：§f" + args[3]);
            sender.sendMessage("§7可用：§f" + String.join("、", ids) + "§7，或 §fall");
            return true;
        }
        PlayerAssets.addDanfang(name, id);
        String label = PillsScript.pillNameOf(id);
        sender.sendMessage("§a已给 §e" + name + " §a丹方权限 §f" + id
                + (label == null ? "" : "§7（" + label + "）"));
        target.sendMessage("§d[丹方] 管理员为你解锁了丹方 §f" + (label == null ? id : label) + "§d。");
        return true;
    }

    /** /tr set <玩家> stage <第几步> */
    private boolean setStage(CommandSender sender, Player target, String[] args) {
        int stage;
        try {
            stage = Integer.parseInt(args[3]);
        } catch (NumberFormatException e) {
            sender.sendMessage("§c步数必须是整数：§f" + args[3]);
            return true;
        }
        int max = AscensionPathScript.stageCount();
        if (stage < 0 || stage > max) {
            sender.sendMessage("§c步数范围 0~" + max + "（共 " + max + " 步）。");
            return true;
        }
        AscensionPathScript.StageGrant result = AscensionPathScript.grantStage(target, stage);
        if (result == null) {
            sender.sendMessage("§c设置失败，请查日志。");
            return true;
        }

        // 阶段号与任务完成标记是一起动的，提示里两个方向都要说清楚
        StringBuilder detail = new StringBuilder();
        if (result.completedTasks() > 0) {
            detail.append("，补完 §f").append(result.completedTasks()).append(" §a个任务（奖励已发放）");
        }
        if (result.revokedTasks() > 0) {
            detail.append("，撤销 §c").append(result.revokedTasks()).append(" §a个任务标记（已发奖励不回收）");
        }
        if (result.bossReadyCleared()) {
            detail.append("，§c一并收回了 BOSS 挑战资格");
        }

        sender.sendMessage("§a已把 §e" + target.getName() + " §a的升维之路设到第 §f" + stage
                + " §a步" + detail + "。");

        if (stage > 0) {
            String taskName = AscensionPathScript.taskNameOfStage(stage);
            target.sendMessage("§d[升维] 管理员把你" + (result.revokedTasks() > 0 ? "回退到" : "推进到")
                    + "第 §f" + stage + " §d步"
                    + (taskName == null ? "" : "（当前阶段：§f" + taskName + "§d）") + "。");
        } else {
            target.sendMessage("§d[升维] 管理员把你的升维进度重置到第 0 步。");
        }
        return true;
    }

    /** /tr set <玩家> jingjie <dandao|xiulian> <等级> */
    private boolean setJingjie(CommandSender sender, Player target, String[] args) {
        if (args.length < 5) {
            sender.sendMessage("§c用法：§f/tr set " + target.getName()
                    + " jingjie <dandao|xiulian> <等级>");
            return true;
        }
        int level;
        try {
            level = Integer.parseInt(args[4]);
        } catch (NumberFormatException e) {
            sender.sendMessage("§c等级必须是整数：§f" + args[4]);
            return true;
        }
        String which = args[3].toLowerCase(Locale.ROOT);

        if ("dandao".equals(which)) {
            int max = PillsScript.maxDanRank();
            if (level < 0 || level > max) {
                sender.sendMessage("§c丹道境界范围 0~" + max + "（0=未入阶 … " + max + "="
                        + PillsScript.danRankName(max) + "）。");
                return true;
            }
            int exp = PillsScript.setDanRank(target.getName(), level);
            if (exp < 0) {
                sender.sendMessage("§c设置失败：存档写入未生效，请查日志。");
                return true;
            }
            String rank = PillsScript.danRankName(level);
            sender.sendMessage("§a已把 §e" + target.getName() + " §a的丹道境界设为 §6" + rank
                    + "§a（熟练度 §f" + exp + "§a）");
            target.sendMessage("§6[丹道] 管理员把你的丹道境界设为 §f" + rank + "§6。");
            return true;
        }
        if ("xiulian".equals(which)) {
            int max = RealmScript.maxRealmLevel();
            if (level < 0 || level > max) {
                sender.sendMessage("§c修炼境界范围 0~" + max + "（0="
                        + RealmScript.realmNameOf(0) + " … " + max + "="
                        + RealmScript.realmNameOf(max) + "）。");
                return true;
            }
            if (!RealmScript.setRealmLevel(target, level)) {
                sender.sendMessage("§c设置失败：§f" + target.getName()
                        + "§c 还没有开辟境界（需先用道具开辟）。");
                return true;
            }
            String rank = RealmScript.realmNameOf(level);
            sender.sendMessage("§a已把 §e" + target.getName() + " §a的修炼境界设为 §d" + rank);
            target.sendMessage("§d[境界] 管理员把你的修炼境界设为 §f" + rank + "§d。");
            return true;
        }
        sender.sendMessage("§c只支持 §fdandao§c（丹帝体系）或 §fxiulian§c（糖帝体系）。");
        return true;
    }

    /** /tr set <玩家> attr <属性id|名称> <数值> */
    private boolean setAttr(CommandSender sender, Player target, String[] args) {
        if (args.length < 5) {
            sender.sendMessage("§c用法：§f/tr set " + target.getName() + " attr <属性> <数值>");
            sender.sendMessage("§7属性可用 id §fTr_dy01~Tr_dy09§7 或中文名，如 §f灵露润体");
            return true;
        }
        int value;
        try {
            value = Integer.parseInt(args[4]);
        } catch (NumberFormatException e) {
            sender.sendMessage("§c数值必须是整数：§f" + args[4]);
            return true;
        }
        if (value < 0) {
            sender.sendMessage("§c数值不能为负。");
            return true;
        }
        String attrId = RealmScript.resolveAttrId(args[3]);
        if (attrId == null) {
            sender.sendMessage("§c未知属性：§f" + args[3]);
            sender.sendMessage("§7可用：§f" + String.join("、", RealmScript.attrIds()));
            return true;
        }
        if (!RealmScript.setAttr(target, attrId, value)) {
            sender.sendMessage("§c设置失败：§f" + target.getName()
                    + "§c 还没有开辟境界（需先用道具开辟）。");
            return true;
        }
        String attrName = RealmScript.attrNameOf(attrId);
        sender.sendMessage("§a已把 §e" + target.getName() + " §a的属性 §f"
                + (attrName == null ? attrId : attrName) + "§a 设为 §f" + value);
        target.sendMessage("§d[境界] 管理员把你的属性 §f"
                + (attrName == null ? attrId : attrName) + "§d 设为 §f" + value + "§d。");
        return true;
    }

    /** /tr set <玩家> tasks <任务id|all> —— 中章任务完成进度（逐个强制完成并发奖励）。 */
    private boolean setTasks(CommandSender sender, Player target, String[] args) {
        String name = target.getName();
        java.util.List<String> ids = QuestsScript.taskIds();
        if ("all".equalsIgnoreCase(args[3])) {
            int n = QuestsScript.completeAllTasks(target);
            sender.sendMessage("§a已把 §e" + name + " §a的中章任务设为§f全部完成§a。"
                    + (n > 0 ? "§7（本次新完成 " + n + " / " + ids.size() + " 项，奖励已发放）"
                             : "§7（原本就已全部完成）"));
            target.sendMessage("§d[中章任务] 管理员将你的任务进度设为全部完成。");
            return true;
        }
        String id = null;
        for (String t : ids) {
            if (t.equalsIgnoreCase(args[3])) {
                id = t;
                break;
            }
        }
        if (id == null) {
            sender.sendMessage("§c未知任务：§f" + args[3]);
            sender.sendMessage("§7可用：§f" + String.join("、", ids) + "§7，或 §fall");
            return true;
        }
        int n = QuestsScript.completeUpTo(target, id);
        String title = QuestsScript.taskNameOf(id);
        sender.sendMessage("§a已把 §e" + name + " §a的中章任务进度推进到 §f" + id
                + (title == null ? "" : "§7（" + title + "§7）")
                + (n > 0 ? "§a，新完成 " + n + " 项（含前置），奖励已发放" : "§7（该进度早已达成）"));
        target.sendMessage("§d[中章任务] 管理员将你的任务进度推进到 §f"
                + (title == null ? id : title) + "§d。");
        return true;
    }

    /** 去掉 double 的多余小数尾巴（10.0 → 10，10.5 → 10.5）。 */
    private static String trim(double v) {
        if (v == Math.rint(v) && !Double.isInfinite(v)) {
            return String.valueOf((long) v);
        }
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    /** 子命令级权限判定：控制台永远通过，玩家需要对应节点或 OP。 */
    private boolean checkSubPerm(CommandSender sender, String sub) {
        String need = subPerm(sub);
        if (need == null) return true;
        if (!(sender instanceof Player player)) return true;   // 控制台
        if (Perms.has(player, need)) return true;
        try {
            if (player.isOp()) return true;
        } catch (Throwable ignored) {
            // 忽略
        }
        sender.sendMessage("§c需要权限 §f" + need + " §c（或 OP）才能执行 /tr " + sub + "。");
        return false;
    }

    /** 安静版权限判定（补全 / help 列表用，不发消息）。 */
    private boolean canUse(CommandSender sender, String sub) {
        String need = subPerm(sub);
        if (need == null) return true;
        if (!(sender instanceof Player player)) return true;
        if (Perms.has(player, need)) return true;
        try {
            return player.isOp();
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ==================================================================
    // help
    // ==================================================================

    private void help(CommandSender sender, String label) {
        sender.sendMessage("§6§l糖然科技 §7指令");
        sender.sendMessage("§f/" + label + " help §7— 这份帮助");
        sender.sendMessage("§f/" + label + " bind §7— 消耗手持的问天玉碟，解锁 sell / account");
        sender.sendMessage("§f/" + label + " account §7— 查看自己的道源 / 功德余额");
        sender.sendMessage("§f/" + label + " sell [all|sfid] §7— 出售背包里的可兑换材料");
        sender.sendMessage("§8  只收与兑换表原始物品完全一致的（附魔 / 改名 / lore 改动都不收）");
        sender.sendMessage("§8  按 Tab 可列出 all 与全部可出售 sfid");
        sender.sendMessage("§f/" + label + " buy §7— 打开浮生当铺主界面");
        sender.sendMessage("§f/" + label + " buy <id|中文名> [数量] §7— 直接购买（按 Tab 列 id）");
        if (canUse(sender, "give")) {
            sender.sendMessage("§f/" + label + " give <玩家> huobi <daoyuan|gongde> <数量>");
            sender.sendMessage("§f/" + label + " give <玩家> danyao <丹药id|中文名> <品阶> [数量]");
            sender.sendMessage("§8  品阶：" + String.join(" / ", PillsScript.qualities())
                    + "（默认无暇）");
        }
        if (canUse(sender, "set")) {
            sender.sendMessage("§f/" + label + " set <玩家> yihuo|danfang <id|all>");
            sender.sendMessage("§f/" + label + " set <玩家> stage <第几步>");
            sender.sendMessage("§f/" + label + " set <玩家> jingjie <dandao|xiulian> <等级>");
            sender.sendMessage("§f/" + label + " set <玩家> attr <属性|Tr_dy01~09> <数值>");
        }
        if (canUse(sender, "zkhct")) {
            sender.sendMessage("§f/" + label + " zkhct §7— 打开终刻合成台配方删除界面");
            sender.sendMessage("§8  点配方格子即删除，玩家侧立刻刷新（无备份）");
            sender.sendMessage("§8  只列磁盘上的配方；jar 内置的（糖心 / 自动甘霖神龛）删不掉");
        }
        if (canUse(sender, "storage")) {
            sender.sendMessage("§f/" + label + " storage <玩家> §7— 以该玩家的数据打开储物空间，可增删物品");
            sender.sendMessage("§8  改动直接写入对方存档；目标玩家必须已开辟储物空间");
        }
        if (canUse(sender, "import")) {
            sender.sendMessage("§f/" + label + " import §7— 从 RSC 导入玩家数据（默认只预览）");
            sender.sendMessage("§8  --apply §7真正写入  §8--source <目录> §7指定源目录");
            sender.sendMessage("§8  --only <命名空间,...> §7只导指定命名空间  §8--overwrite §7覆盖已有同名文档");
        }
        if (canUse(sender, "reload")) {
            sender.sendMessage("§f/" + label + " reload §7— 重载糖然科技运行期缓存（Yaml / 皮肤 / 外观索引）");
        }
        sender.sendMessage("§7存储后端：§f" + (Store.available()
                ? "SQLite（" + Store.databaseFile().getName() + "）"
                : "文件（SQLite 不可用，已降级）"));
        Map<String, Integer> ns = Store.namespaces();
        sender.sendMessage("§7库内数据：" + (ns.isEmpty() ? "§8空" : describeNamespaces(ns)));
        sender.sendMessage("§7权限层：§f" + Perms.status());
        sender.sendMessage("§8提示：物品 / 配方 / Java 代码的改动无法热生效，需重启服务器。");
    }

    // ==================================================================
    // reload —— 只清运行期缓存，并如实报告哪些改动不会生效
    // ==================================================================

    private boolean doReload(CommandSender sender, String label) {
        long t = System.currentTimeMillis();
        sender.sendMessage("§6[重载] §7开始……");
        int ok = 0, fail = 0;

        try {
            Yaml.clearCache();
            ok++;
        } catch (Throwable e) {
            fail++;
            TT.log("[重载] 清空 Yaml 缓存失败: " + e);
        }
        try {
            Read.clearSkinCache();
            ok++;
        } catch (Throwable e) {
            fail++;
            TT.log("[重载] 清空皮肤贴图缓存失败: " + e);
        }
        try {
            MissingItems.reset();
            ok++;
        } catch (Throwable e) {
            fail++;
            TT.log("[重载] 重置缺项记录失败: " + e);
        }
        try {
            Stacks.buildAppearanceIndex();
            ok++;
        } catch (Throwable e) {
            fail++;
            TT.log("[重载] 重建外观索引失败: " + e);
        }

        long ms = System.currentTimeMillis() - t;
        sender.sendMessage("§6[重载] §a缓存已清空 §7（" + ok + " 项成功"
                + (fail > 0 ? "，§c" + fail + " 项失败（见日志）§7" : "") + "，耗时 " + ms + "ms）");

        // 如实报告 jar 状态：让服主一眼看出自己是不是在测旧版本
        File jar = jarFile();
        if (jar != null && jar.isFile()) {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            sender.sendMessage("§6[重载] §7当前 jar：§f" + jar.getName()
                    + " §7构建于 §f" + fmt.format(new Date(jar.lastModified())));
            try {
                RuntimeMXBean mx = ManagementFactory.getRuntimeMXBean();
                if (jar.lastModified() > mx.getStartTime()) {
                    sender.sendMessage("§e[重载] jar 在上次启动之后被替换过——"
                            + "§f磁盘上是新版本，但 §cJVM 里跑的还是旧类§f，需重启才生效。");
                }
            } catch (Throwable ignored) {
                // 忽略
            }
        }

        sender.sendMessage("§e[重载] 以下改动 §c不会§e 因为本次重载而生效：");
        sender.sendMessage("§8  · §7物品 / 机器 / 配方定义（jar 内 content/*.yml，Slimefun 注册不可撤销）");
        sender.sendMessage("§8  · §7Java 代码（JVM 无法卸载已加载的类）");
        sender.sendMessage("§7要真正应用改动：重启服务器。");
        return true;
    }

    /** 找到正在运行的 jar 文件（拿不到就返回 null，不影响功能）。 */
    private static File jarFile() {
        try {
            if (TT.plugin() == null) return null;
            var src = TT.plugin().getClass().getProtectionDomain().getCodeSource();
            if (src == null || src.getLocation() == null) return null;
            return new File(src.getLocation().toURI());
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ==================================================================
    // import —— 原样保留
    // ==================================================================

    private boolean importData(CommandSender sender, String label, String[] args) {
        boolean apply = false;
        boolean overwrite = false;
        File source = resolveSource();
        Set<String> only = new LinkedHashSet<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            switch (a.toLowerCase(Locale.ROOT)) {
                case "--apply" -> apply = true;
                case "--overwrite" -> overwrite = true;
                case "--dry-run" -> apply = false;
                case "--source" -> {
                    if (i + 1 >= args.length) {
                        sender.sendMessage("§c--source 后面要跟目录路径。");
                        return true;
                    }
                    source = new File(args[++i]);
                }
                case "--only" -> {
                    if (i + 1 >= args.length) {
                        sender.sendMessage("§c--only 后面要跟命名空间（逗号分隔，可多个，如 境界,储物空间）。");
                        return true;
                    }
                    for (String part : args[++i].split("[,，]")) {
                        String ns = part.trim();
                        if (!ns.isEmpty()) only.add(ns);
                    }
                }
                default -> {
                    sender.sendMessage("§c未知参数：" + a);
                    help(sender, label);
                    return true;
                }
            }
        }

        if (!Store.available()) {
            sender.sendMessage("§cSQLite 后端不可用（见启动日志「[存储]」），导入无处可写。"
                    + "请先修好数据库再试。");
            return true;
        }
        if (source == null || !source.isDirectory()) {
            sender.sendMessage("§c没有找到 RSC 玩家数据目录，以下位置都试过了：");
            for (File c : sourceCandidates()) {
                sender.sendMessage("§8 - §7" + c.getAbsolutePath() + " §8(" + (c.isDirectory() ? "存在" : "不存在") + ")");
            }
            sender.sendMessage("§7把 RSC 数据文件夹放到上面任一位置，或用 §f--source <目录> §7直接指定"
                    + "（目录结构须为 §f<命名空间>/<玩家名>.json§7）。");
            return true;
        }

        final File src = source;
        final boolean doApply = apply;
        final boolean doOverwrite = overwrite;
        final Set<String> onlyNs = only;

        sender.sendMessage("§6[导入] §f源目录：§7" + src.getAbsolutePath());
        sender.sendMessage("§6[导入] §f模式：" + (doApply ? "§c写入（--apply）" : "§a预览（不会写入）")
                + (doOverwrite ? " §7+ 覆盖已有" : ""));
        if (!onlyNs.isEmpty()) sender.sendMessage("§6[导入] §f只导：" + String.join(", ", onlyNs));

        // 导入可能把旧 JSON 直接补进本插件的数据目录（--source 可以指向它），
        // 先作废「磁盘无此文件」的负缓存，保证导入后立刻能读到
        AddonPaths.clearLegacyFileAbsentCache();

        // 扫描要读成百上千个文件，放到异步线程；结果回主线程发消息
        Bukkit.getScheduler().runTaskAsynchronously(TT.plugin(), () -> {
            Store.ImportReport rep;
            try {
                rep = Store.importLegacy(src, onlyNs, doOverwrite, !doApply);
            } catch (Throwable t) {
                Bukkit.getScheduler().runTask(TT.plugin(), () ->
                        sender.sendMessage("§c[导入] 失败：" + t));
                return;
            }
            Bukkit.getScheduler().runTask(TT.plugin(), () -> report(sender, rep, doApply, onlyNs));
        });
        return true;
    }

    private void report(CommandSender sender, Store.ImportReport rep, boolean applied, Set<String> onlyNs) {
        if (rep.total() == 0) {
            sender.sendMessage("§7[导入] 源目录里没有可导入的玩家数据（*.json）。");
            return;
        }
        sender.sendMessage("§6[导入] §f" + rep.summary());
        if (!rep.perNs().isEmpty()) {
            List<String> parts = new ArrayList<>();
            int shown = 0;
            for (Map.Entry<String, Integer> e : rep.perNs().entrySet()) {
                parts.add(e.getKey() + " ×" + e.getValue());
                if (++shown >= 15) break;
            }
            sender.sendMessage("§7[导入] 命名空间（扫到的文件数）：" + String.join(" §8| §7", parts));
        }
        // --only 点名的命名空间在源目录里一个文件都没扫到 → 明确说出来，别让用户猜
        if (onlyNs != null && !onlyNs.isEmpty()) {
            List<String> missing = new ArrayList<>();
            for (String ns : onlyNs) {
                if (!rep.perNs().containsKey(ns)) missing.add(ns);
            }
            if (!missing.isEmpty()) {
                sender.sendMessage("§e[导入] 这些命名空间在源目录里没有扫到任何文件："
                        + String.join(", ", missing));
                sender.sendMessage("§e      请确认源目录下是否存在 §f<命名空间>/<玩家名>.json§e。");
            }
        }
        if (!rep.samples().isEmpty()) {
            sender.sendMessage("§7[导入] 样例：" + String.join(", ", rep.samples()));
        }
        if (rep.failed() > 0) {
            sender.sendMessage("§c[导入] " + rep.failed() + " 份文件解析/写入失败，已跳过（原文件未动）。");
        }
        if (rep.skipped() > 0 && rep.created() == 0 && rep.overwritten() == 0) {
            sender.sendMessage("§e[导入] 库内已有同名文档，默认跳过（保护现有进度）。");
            sender.sendMessage("§e      如需用 RSC 数据覆盖库内进度，请加 §f--overwrite §e重新执行。");
        }
        if (applied) {
            Store.flush();   // 立刻落库，别等 5 分钟周期 —— 导入是显式管理动作
            // 异步导入期间其他线程可能又记下过「磁盘无此文件」，导入完成后再作废一次
            AddonPaths.clearLegacyFileAbsentCache();
            sender.sendMessage("§a[导入] 已写入 SQLite。当前库内："
                    + describeNamespaces(Store.namespaces()));
        } else {
            sender.sendMessage("§e[导入] 这是预览。确认无误后执行 §f/tr import --apply §e真正写入。");
        }
    }

    private static String describeNamespaces(Map<String, Integer> ns) {
        if (ns == null || ns.isEmpty()) return "（空）";
        List<String> parts = new ArrayList<>();
        int shown = 0;
        for (Map.Entry<String, Integer> e : ns.entrySet()) {
            parts.add(e.getKey() + " ×" + e.getValue());
            if (++shown >= 12) break;
        }
        return String.join(" §8| §7", parts);
    }

    /** 按候选顺序解析默认源目录；都不存在返回 null。 */
    private static File resolveSource() {
        for (File c : sourceCandidates()) {
            if (c.isDirectory()) return c;
        }
        return null;
    }

    // ==================================================================
    // tab 补全：只补你有权用的
    // ==================================================================

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            String cur = args[0].toLowerCase(Locale.ROOT);
            for (String sub : SUBS) {
                if (sub.startsWith(cur) && canUse(sender, sub)) out.add(sub);
            }
            return out;
        }
        if (!canUse(sender, args[0])) return out;

        if (args.length >= 2 && "sell".equalsIgnoreCase(args[0])) {
            // 第一项固定是 all，接着是排好序的全部可出售 sfid
            String cur = args[args.length - 1].toUpperCase(Locale.ROOT);
            String curRaw = args[args.length - 1];
            if ("all".startsWith(curRaw.toLowerCase(Locale.ROOT))) out.add("all");
            for (String id : HeavenCurrencyScript.sellableIds()) {
                if (id.startsWith(cur) && !out.contains(id)) out.add(id);
            }
            return out;
        }
        if (args.length == 2 && "buy".equalsIgnoreCase(args[0])) {
            // 商品 id 补全（上限 50 条，避免上千个商品把客户端补全卡住）
            out.addAll(LifeshopCatalog.searchIds(args[1], 50));
            return out;
        }
        if (args.length >= 2 && "import".equalsIgnoreCase(args[0])) {
            String cur = args[args.length - 1].toLowerCase(Locale.ROOT);
            for (String opt : new String[]{"--apply", "--overwrite", "--source", "--only"}) {
                if (opt.startsWith(cur) && !java.util.Arrays.asList(args).contains(opt)) out.add(opt);
            }
            return out;
        }

        // ---- give / set 的补全 ----
        boolean isGive = "give".equalsIgnoreCase(args[0]);
        boolean isSet = "set".equalsIgnoreCase(args[0]);
        if (!isGive && !isSet) return out;

        String cur = args[args.length - 1].toLowerCase(Locale.ROOT);

        // 第 2 位：在线玩家名
        if (args.length == 2) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(cur)) out.add(p.getName());
            }
            return out;
        }

        // 第 3 位：分类
        if (args.length == 3) {
            String[] kinds = isGive
                    ? new String[]{"huobi", "danyao"}
                    : new String[]{"yihuo", "danfang", "stage", "jingjie", "attr", "tasks"};
            for (String k : kinds) {
                if (k.startsWith(cur)) out.add(k);
            }
            return out;
        }

        String kind = args[2].toLowerCase(Locale.ROOT);

        // 第 4 位：具体目标
        if (args.length == 4) {
            if (isGive && "huobi".equals(kind)) {
                for (String c : new String[]{"daoyuan", "gongde"}) {
                    if (c.startsWith(cur)) out.add(c);
                }
            } else if (isGive && "danyao".equals(kind)) {
                addPrefixed(out, PillsScript.pillIds(), cur);
            } else if (isSet && "yihuo".equals(kind)) {
                if ("all".startsWith(cur)) out.add("all");
                addPrefixed(out, List.of(YANHUO_IDS), cur);
            } else if (isSet && "danfang".equals(kind)) {
                if ("all".startsWith(cur)) out.add("all");
                addPrefixed(out, PillsScript.pillIds(), cur);
            } else if (isSet && "stage".equals(kind)) {
                for (int i = 0; i <= AscensionPathScript.stageCount(); i++) {
                    String s = String.valueOf(i);
                    if (s.startsWith(cur)) out.add(s);
                }
            } else if (isSet && "jingjie".equals(kind)) {
                for (String c : new String[]{"dandao", "xiulian"}) {
                    if (c.startsWith(cur)) out.add(c);
                }
            } else if (isSet && "attr".equals(kind)) {
                addPrefixed(out, RealmScript.attrIds(), cur);
            } else if (isSet && "tasks".equals(kind)) {
                if ("all".startsWith(cur)) out.add("all");
                addPrefixed(out, QuestsScript.taskIds(), cur);
            }
            return out;
        }

        // 第 5 位：品阶（give danyao）/ 等级（set jingjie）
        if (args.length == 5) {
            if (isGive && "danyao".equals(kind)) {
                addPrefixed(out, PillsScript.qualities(), cur);
            } else if (isSet && "jingjie".equals(kind)) {
                int max = "dandao".equals(args[3].toLowerCase(Locale.ROOT))
                        ? PillsScript.maxDanRank() : RealmScript.maxRealmLevel();
                for (int i = 0; i <= max; i++) {
                    String s = String.valueOf(i);
                    if (s.startsWith(cur)) out.add(s);
                }
            }
            // set attr 的数值是任意整数，不补全
            return out;
        }
        return out;
    }

    /** 把 {@code candidates} 里以 {@code prefix} 开头的项加进补全（忽略大小写）。 */
    private static void addPrefixed(List<String> out, List<String> candidates, String prefix) {
        for (String c : candidates) {
            if (c.toLowerCase(Locale.ROOT).startsWith(prefix) && !out.contains(c)) out.add(c);
        }
    }
}

