package com.tangran.tangrantech.util;

import com.tangran.tangrantech.TT;
import java.util.Locale;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.cacheddata.CachedPermissionData;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.Node;
import net.luckperms.api.platform.PlayerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.RegisteredServiceProvider;

/**
 * 权限层：<b>有 LuckPerms 就 hook 它，没有就回落 Bukkit 原生判定</b>。
 *
 * <h2>两类节点</h2>
 * <table border="1">
 *   <caption>节点表</caption>
 *   <tr><th>节点</th><th>作用</th><th>谁发放</th></tr>
 *   <tr><td>{@value #NODE_ADMIN}</td><td>管理员：指令、管理员物品、场地保护放行</td><td>服主在权限组里配</td></tr>
 *   <tr><td>{@value #NODE_COMPILER}</td><td>终刻合成台编译器（中章管理员物品）</td><td>服主</td></tr>
 *   <tr><td>{@value #NODE_ARENA_BYPASS}</td><td>挑战世界场地保护放行（管理员进场地不被拦）</td><td>服主</td></tr>
 *   <tr><td>{@value #NODE_IMPORT}</td><td>{@code /tr import} 数据导入</td><td>服主</td></tr>
 *   <tr><td>{@value #NODE_STORAGE}</td><td>储物空间准入（开辟石使用时自动发放）</td><td>插件发放，可被回收</td></tr>
 *   <tr><td>{@code tangrantech.yanhuo.&lt;id&gt;}</td><td>已掌握某种异火（获得时自动发放）</td><td>插件发放</td></tr>
 *   <tr><td>{@code tangrantech.danfang.&lt;id&gt;}</td><td>已学会某种丹方（学会时自动发放）</td><td>插件发放</td></tr>
 * </table>
 *
 * <h2>判定优先级</h2>
 * <p>「玩法资格」类（储物空间 / 异火 / 丹方）一律<b>存档为主、权限为辅</b>：
 * 存档里有就算有（旧档不会因为没节点而失去资格），权限里有也算有
 * （管理员可以直接用 {@code /lp user <玩家> permission set ...} 发放资格）。
 * 「管理侧」只认权限节点或 OP。</p>
 *
 * <h2>为什么 LuckPerms 引用必须隔离在 {@link Hook} 里（v2.1.10 教训）</h2>
 * <p>旧版把 {@code LuckPerms} / {@code Node} 直接写在本类方法体里，只在运行入口判
 * {@code getPlugin("LuckPerms") != null} —— 这挡不住 JVM 的<b>类链接（验证）阶段</b>：
 * 验证器解析本类方法体时就需要加载 {@code net.luckperms.api.node.Node} 等类型做类型核查，
 * 守卫代码还没来得及执行，类加载就先抛 {@code NoClassDefFoundError} 了
 * （实测：26.3 服未装 LuckPerms，{@code Setup.loadAll} 在 {@code Perms.init()} 处整段中断）。
 * 旧测试服一直装着 LuckPerms，类能正常解析，这个雷才从未暴露。</p>
 *
 * <p>现在的结构：全部 LP 类型引用只出现在嵌套类 {@link Hook} 里，外层 {@code Perms}
 * 的字段与方法签名<b>零 LP 类型</b>；{@link #init()} 先判插件在场，通过后才首次触碰
 * {@code Hook}（首次调用 {@code Hook.create()} 才触发它的加载与验证）——
 * 没装 LuckPerms 时 {@code Hook} 永不加载，NCDFE 在结构上不可能发生。</p>
 *
 * <h2>为什么用 {@link Bukkit#getServicesManager()}</h2>
 * <p>LuckPerms 在 Bukkit 平台把 {@link LuckPerms} 注册进 ServicesManager；
 * 服务不存在说明没装 / 还没启用，此时全部走 {@link Player#hasPermission(String)}。</p>
 */
public final class Perms {

    private Perms() {}

    public static final String NODE_ADMIN = "tangrantech.admin";
    public static final String NODE_COMPILER = "tangrantech.admin.compiler";
    public static final String NODE_ARENA_BYPASS = "tangrantech.admin.arena";
    public static final String NODE_IMPORT = "tangrantech.command.import";
    public static final String NODE_STORAGE = "tangrantech.storage.unlocked";
    /** /tr sell 与 /tr account 的使用资格（/tr bind 消耗一块问天玉碟后发放）。 */
    public static final String NODE_TRADE = "tangrantech.trade.unlocked";
    public static final String NODE_YANHUO_PREFIX = "tangrantech.yanhuo.";
    public static final String NODE_DANFANG_PREFIX = "tangrantech.danfang.";

    /** LuckPerms 钩子；{@code null} = 未安装 / 未就绪（全部回落 Bukkit）。
     *  volatile：判定高频读（脚本 tick / 事件），发放走异步线程写。 */
    private static volatile Hook hook;

    /** 是否已 hook 到 LuckPerms。 */
    public static boolean hooked() {
        return hook != null;
    }

    /** 插件启动时调用一次；没有 LuckPerms 时只记一条日志。 */
    public static void init() {
        hook = null;
        try {
            if (Bukkit.getPluginManager().getPlugin("LuckPerms") == null) {
                TT.log("[权限] 未检测到 LuckPerms，权限判定回落 Bukkit（hasPermission / isOp）");
                return;
            }
            // 守卫顺序是关键：先确认插件在场，再首次触碰 Hook ——
            // Hook 类的字段与方法签名引用 LP API 类型，类验证阶段就要解析它们，
            // 所以「没装 LuckPerms 时绝不加载 Hook」必须在结构上保证
            hook = Hook.create();
            TT.log(hook != null
                    ? "[权限] 已 hook LuckPerms（节点判定走其缓存数据，含组继承与上下文）"
                    : "[权限] LuckPerms 已安装但 API 未就绪，本次回落 Bukkit 判定");
        } catch (Throwable t) {
            hook = null;
            TT.log("[权限] LuckPerms hook 失败，回落 Bukkit 判定: " + t);
        }
    }

    // ==================================================================
    // 判定
    // ==================================================================

    /** 是否拥有某节点（LuckPerms 走缓存数据，含继承与上下文）。 */
    public static boolean has(Player player, String node) {
        if (player == null || node == null) return false;
        Hook h = hook;
        if (h != null) {
            try {
                return h.check(player, node);
            } catch (Throwable ignored) {
                // 缓存未加载等情形 → 下面回落
            }
        }
        try {
            return player.hasPermission(node);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 任一节点成立即通过。 */
    public static boolean hasAny(Player player, String... nodes) {
        if (nodes == null) return false;
        for (String n : nodes) {
            if (has(player, n)) return true;
        }
        return false;
    }

    /** 是否在某个权限组里（LuckPerms 的组节点约定 {@code group.<组名>}）。 */
    public static boolean inGroup(Player player, String group) {
        return group != null && has(player, "group." + group.toLowerCase(Locale.ROOT));
    }

    /** 管理侧统一判定：OP 或 {@value #NODE_ADMIN}（或其任意子节点）。 */
    public static boolean admin(Player player) {
        if (player == null) return false;
        try {
            if (player.isOp()) return true;
        } catch (Throwable ignored) {
            // 忽略
        }
        return has(player, NODE_ADMIN) || has(player, NODE_COMPILER) || has(player, NODE_IMPORT);
    }

    /** 终刻合成台编译器（管理员物品）的准入。 */
    public static boolean compiler(Player player) {
        if (player == null) return false;
        try {
            if (player.isOp()) return true;
        } catch (Throwable ignored) {
            // 忽略
        }
        return has(player, NODE_COMPILER) || has(player, NODE_ADMIN);
    }

    /** 挑战世界场地保护的放行（管理员/维护用）。 */
    public static boolean arenaBypass(Player player) {
        if (player == null) return false;
        try {
            if (player.isOp()) return true;
        } catch (Throwable ignored) {
            // 忽略
        }
        return has(player, NODE_ARENA_BYPASS) || has(player, NODE_ADMIN);
    }

    // ==================================================================
    // 发放 / 回收（只对「玩法资格」用）
    // ==================================================================

    /**
     * 给在线玩家发放（或回收）一个布尔节点。
     *
     * <p>LuckPerms 侧走 {@code UserManager#modifyUser}：它在后台线程读-改-写并落盘，
     * 不阻塞主线程；失败只记日志（资格本身还有存档兜底，不会因为权限写失败而丢东西）。
     * 没装 LuckPerms 时什么也不做 —— 此时资格只存在存档里，判定照样成立。</p>
     *
     * @param value true = 授予，false = 移除
     */
    public static void grant(Player player, String node, boolean value) {
        if (player == null || node == null) return;
        Hook h = hook;
        if (h == null) return;
        try {
            h.grant(player, node, value);
        } catch (Throwable t) {
            TT.log("[权限] 写入节点 " + node + " 失败: " + t);
        }
    }

    /** 把物品/异火 id 规范成合法的权限键（小写 + 只留 [a-z0-9_.-]）。 */
    public static String nodeKey(String raw) {
        if (raw == null || raw.isBlank()) return "unknown";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.'
                    ? c : '_');
        }
        return sb.toString();
    }

    /** 异火资格节点。 */
    public static String yanhuoNode(String id) {
        return NODE_YANHUO_PREFIX + nodeKey(id);
    }

    /** 丹方资格节点。 */
    public static String danfangNode(String id) {
        return NODE_DANFANG_PREFIX + nodeKey(id);
    }

    /** 供 {@code /tr} 指令展示的一行状态。 */
    public static String status() {
        return hook == null ? "未 hook（回落 Bukkit hasPermission / isOp）" : "已 hook LuckPerms";
    }

    /**
     * <b>全部</b> LuckPerms API 类型引用都隔离在本嵌套类里。
     *
     * <p>外层 {@code Perms} 对本类的引用只有「{@code null} 判断 + 调方法」——
     * 本类是插件自带的类，外层验证时可以正常解析；而<b>本类自身</b>的加载与验证
     * 被推迟到 {@link #create()} 首次调用（即 LuckPerms 确认在场之后），
     * 此时它引用的 LP 类型一定能解析。这是 compileOnly 依赖的标准隔离范式。</p>
     */
    private static final class Hook {

        private final LuckPerms api;

        private Hook(LuckPerms api) {
            this.api = api;
        }

        /** 只在 LuckPerms 插件确认在场时调用（见 {@link Perms#init()} 的守卫顺序）。 */
        static Hook create() {
            RegisteredServiceProvider<LuckPerms> reg =
                    Bukkit.getServicesManager().getRegistration(LuckPerms.class);
            if (reg == null || reg.getProvider() == null) return null;
            return new Hook(reg.getProvider());
        }

        /** 走 LuckPerms 缓存数据判定（含组继承与上下文）；失败抛异常由调用方回落。 */
        boolean check(Player player, String node) {
            PlayerAdapter<Player> adapter = api.getPlayerAdapter(Player.class);
            CachedPermissionData data = adapter.getPermissionData(player);
            return data.checkPermission(node).asBoolean();
        }

        /** 异步读-改-写并落盘，不阻塞主线程。 */
        void grant(Player player, String node, boolean value) {
            api.getUserManager().modifyUser(player.getUniqueId(), (User user) -> {
                if (value) {
                    user.data().add(Node.builder(node).value(true).build());
                } else {
                    user.data().remove(Node.builder(node).value(true).build());
                }
            }).exceptionally(t -> {
                TT.log("[权限] 写入节点 " + node + "（" + player.getName() + "）失败: " + t);
                return null;
            });
        }
    }
}
