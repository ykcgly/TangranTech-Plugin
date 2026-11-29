package com.tangran.tangrantech.native_scripts;

import org.bukkit.plugin.Plugin;

/**
 * 原生脚本接口（对齐 Komutech 的 {@code NativeScript}）。
 *
 * <p>原 RSC 版中，每个 {@code scripts/*.js} 在加载期被求值一次，脚本自行注册 Bukkit 监听，
 * 并由 RSC 在特定时机回调约定函数（如 {@code onUse}、{@code tick}）。
 * 原生化后每个脚本对应一个本接口的实现类（单例），由 {@link NativeScriptRegistry} 按脚本名索引。</p>
 */
public interface NativeScript {

    /**
     * 注册本脚本所需的运行期监听器。由 {@code Setup#loadAll} 在内容注册完毕后统一调用一次，
     * 对应原 JS 脚本「加载期注册监听」的行为。
     */
    default void registerListeners(Plugin plugin) {}

    /**
     * 插件卸载（disable / 热重载）时的清理钩子，由 {@link NativeScriptRegistry#shutdown()}
     * 逐脚本调用（单条失败不影响其他脚本）。
     *
     * <p>需要收战局、停任务、落盘、清静态表的脚本覆写它。历史教训：曾把清理写成各脚本
     * 的 {@code static shutdown()}（BOSS战 / 装备 / 堆叠机），约定「由拥有方按需调用」
     * —— 但全库没有任何调用方，卸载链实际断裂：插件 disable 后战局不被收，
     * 静态表里的 World/Entity 引用与残留实体让重启自清理、孤儿背包返还的安全闸失效。</p>
     */
    default void onUnload() {}

    /**
     * 本脚本的机器是否需要 Slimefun 的 {@code BlockMenu}。
     *
     * <p>默认 {@code true}：绝大多数 {@code machines.yml} 机器都用 {@code menus.yml} 定义的菜单，
     * 取不到菜单就没什么可干的，跳过这一拍更省。</p>
     *
     * <p><b>可返回 {@code false} 的情形</b>：脚本机器<b>刻意没有 menus.yml 条目</b>
     * —— 界面由脚本自建（存在方块 BlockData 里），tick 逻辑也完全不碰菜单。
     * 如果按默认规则等菜单，一旦该方块没被 Slimefun 建出 BlockMenu，
     * 这台机器就会<b>彻底不工作</b>（玩家表现为「放下去没反应」）。</p>
     */
    default boolean needsMenu() {
        return true;
    }

    /**
     * 机器被玩家挖掉时的回调（对齐原 RSC 脚本的 {@code onBreak}）。
     *
     * <p>默认空实现。需要清理自身状态表（按方块坐标记的缓存、正在进行的动画等）的脚本覆写它。</p>
     *
     * <p><b>不要在这里重复掉落槽里的物品</b>：{@code ScriptMachineItem} 已经把输入/输出槽
     * 的内容并进 {@code drops} 并清空了槽位，这里只需追加脚本私有的额外产出（若有）。</p>
     *
     * @param event 破坏事件
     * @param menu  该方块的 {@code BlockMenu}；可能为 null（机器未建出菜单，或数据已被先行移除）
     * @param drops 掉落表（已含输入/输出槽内容），可追加额外物品
     */
    default void onBreak(org.bukkit.event.block.BlockBreakEvent event,
                         me.mrCookieSlime.Slimefun.api.inventory.BlockMenu menu,
                         java.util.List<org.bukkit.inventory.ItemStack> drops) {}

    /**
     * 是否需要接收<b>左键</b>（{@code LEFT_CLICK_AIR / LEFT_CLICK_BLOCK}）的 {@code onUse} 回调。
     *
     * <p>默认 {@code false}：{@link com.tangran.tangrantech.native_scripts.ScriptItemListener}
     * 对左键是<b>整体不放行</b>的——Bukkit 对左键空挥、开始挖矿、踩踏耕地都会派发
     * {@code PlayerInteractEvent}，而多数脚本的 {@code onUse} 不校验 action，
     * 放行会让「挥一下糖精就吃一颗糖」这类误触发生。</p>
     *
     * <p>只有确实需要左键语义的脚本才覆写为 {@code true}（目前是异火核心控火
     * {@code TR_KH} 的「Shift + 左键切换异火」）。</p>
     */
    default boolean wantsLeftClick() {
        return false;
    }

    /**
     * 调用脚本函数。
     *
     * @param fn   函数名（如 {@code onUse}、{@code tick}）
     * @param args 参数（与原 JS 回调签名一致）
     * @return 脚本返回值；null 表示无返回值
     */
    Object invoke(String fn, Object... args);
}
