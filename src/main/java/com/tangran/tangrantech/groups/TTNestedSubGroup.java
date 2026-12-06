package com.tangran.tangrantech.groups;

import io.github.thebusybiscuit.slimefun4.api.player.PlayerProfile;
import io.github.thebusybiscuit.slimefun4.core.guide.SlimefunGuideMode;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * 「目录型子分类」—— 可以被<b>另一个子分类</b>当作 {@code parent} 的 sub。
 *
 * <h2>解决什么问题</h2>
 * <p>Slimefun 原生的 {@code SubItemGroup} 父类型被写死成 {@code NestedItemGroup}，
 * 所以 {@code parent} 只能指根组，做不出 RSC 那种「章节 → 分类 → 子分类」的多层目录。
 * 本类复用 {@link TTNestedGroup} 的自绘分页能力（36 格/页 + 翻页 + 按钮/入口混排），
 * 但把可见性关掉，让它只作为父页面里的一个入口存在。</p>
 *
 * <h2>为什么不能直接继承 SubItemGroup</h2>
 * <p>{@code SubItemGroup} 的 {@code isVisible / isAccessible / register} 全是
 * {@code final}，而且它的渲染走 Slimefun 原生物品列表，塞不进「打开另一个组」这种条目。
 * 只有 {@code FlexItemGroup} 一支（{@code NestedItemGroup}）能自绘。所以层级目录
 * 只能挂在这一支上。</p>
 *
 * <h2>代价：目录组不能挂物品</h2>
 * <p>{@code FlexItemGroup#add} / {@code #getItems} 直接抛
 * {@code UnsupportedOperationException("You cannot add items to a FlexItemGroup!")}。
 * 因此本类<b>只装子分类入口与按钮，不装 SlimefunItem</b>。需要挂物品的组请让它
 * 不被任何 {@code parent} 引用，那样 {@code GroupLoader} 会给它建
 * {@link TTSubItemGroup}（原生渲染、能挂物品）。</p>
 *
 * <p>{@code GroupLoader} 会在启动时检查「既被当作 parent 又被人把物品挂进来」的组，
 * 并在日志里明确告警——那种配置在框架层面无解，只能拆成两个组。</p>
 */
public class TTNestedSubGroup extends TTNestedGroup {

    /**
     * @param key     组 key（{@code groups.yml} 里的条目 id）
     * @param display 在父页面里显示的图标
     * @param tier    在父页面里的排序键
     * @param title   打开后页面顶部的标题
     */
    public TTNestedSubGroup(NamespacedKey key, ItemStack display, int tier, String title) {
        super(key, display, tier, title);
    }

    /**
     * 主界面永远不显示。
     *
     * <p>{@code NestedItemGroup} 属 Flex 一支，fork 的指南主界面按
     * {@code isVisible(player, profile, mode)} 过滤（不是旧 API {@code isHidden}），
     * 所以这里返回 {@code false} 才能真正藏起来；而它仍可被
     * {@code SlimefunGuide.openItemGroup(...)} 直接打开——那个入口由父页面自己画。</p>
     */
    @Override
    public boolean isVisible(Player player, PlayerProfile profile, SlimefunGuideMode mode) {
        return false;
    }
}
