package com.tangran.tangrantech.groups;

import io.github.thebusybiscuit.slimefun4.api.items.groups.NestedItemGroup;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerProfile;
import io.github.thebusybiscuit.slimefun4.core.guide.SlimefunGuide;
import io.github.thebusybiscuit.slimefun4.core.guide.SlimefunGuideMode;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.implementation.guide.SurvivalSlimefunGuide;
import io.github.thebusybiscuit.slimefun4.utils.ChestMenuUtils;
import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.native_scripts.daofa.AscensionPathScript;
import com.tangran.tangrantech.native_scripts.daofa.QuestsScript;
import com.tangran.tangrantech.util.Stacks;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import me.mrCookieSlime.CSCoreLibPlugin.general.Inventory.ChestMenu;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * 糖然科技的根组「糖然科技」——自绘父组页面，<b>逐行照抄</b> RSC
 * {@code RSCItemGroupLegacy#setup}（实机截图 + 源码双重对照）。
 *
 * <h2>RSC 页面结构（源码实证）</h2>
 * <ol>
 *   <li>{@code createHeader} —— Slimefun 标准头部（第 1 行：返回/设置/搜索）；</li>
 *   <li>{@code slot 1} —— 返回按钮（无历史→主菜单；有历史→goBack；Shift+左键→主菜单）；</li>
 *   <li><b>内容区 slot 9-44（4 行 × 9 = 36 格/页）</b>：全部子项按 {@code getDisplayTier}
 *       升序排序后<b>顺序填充</b>（tier 只是排序键，不是槽位！73 个条目 = 3 页）；</li>
 *   <li>{@code slot 46} = 上一页、{@code slot 52} = 下一页（固定槽位，永远画）；</li>
 *   <li>功能按钮（type: button + actions）点击执行动作、装饰按钮纯展示，
 *       子分类点击经 {@code SlimefunGuide.openItemGroup} 打开。</li>
 * </ol>
 *
 * <p>此前用「tier=槽位、54 格/页」的假设渲染——与 RSC 截图前两行巧合吻合、之后错位，
 * 且 54 格全满导致翻页按钮无处放。以源码为准全部重写。</p>
 */
public class TTNestedGroup extends NestedItemGroup {

    /** 内容页容量：slot 9-44 = 36 格/页（RSC 常量口径）。 */
    private static final int PER_PAGE = 36;
    /** 内容区起始槽位。 */
    private static final int CONTENT_START = 9;
    /** 上一页 / 下一页的固定槽位（RSC 照抄）。 */
    private static final int PREV_SLOT = 46;
    private static final int NEXT_SLOT = 52;

    // ------------------------------------------------------------------
    // 末章门票：只有糖然科技根组的「第三页」需要走完升维之路第 9 步
    // ------------------------------------------------------------------

    /** 受限制的组 key（groups.yml 里 {@code TangranTech} 注册成的小写 key）。 */
    private static final String GATED_GROUP_KEY = "tangrantech";
    /** 升维之路一共要走到第几步才放行末章。 */
    private static final int FINAL_CHAPTER_STAGE = 9;
    /** 末章所在页码（内容区 36 格/页，第 3 页 = 第 73~108 个条目）。 */
    private static final int FINAL_CHAPTER_PAGE = 3;
    /** 末章第 9 步对应的任务 id（{@code STAGES[8].taskId()}）。 */
    private static final String FINAL_CHAPTER_TASK = "sugar_heart";

    /**
     * 本组是否启用末章门票。
     *
     * <p>只认 {@code tangrantech} 这一个根组 —— 别的 nested 组（如果以后有）翻页不受
     * 升维进度影响。</p>
     */
    private boolean gatesFinalChapter() {
        try {
            NamespacedKey key = getKey();
            return key != null && GATED_GROUP_KEY.equalsIgnoreCase(key.getKey());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 玩家是否已解锁末章（升维之路第 9 步走完）。
     *
     * <p>两个来源任一成立即可，避免「任务做完了但没点最后那一下『下一阶段』」的玩家
     * 被卡在门外：</p>
     * <ol>
     *   <li>{@code ascensionStage >= 9}（已经点过推进，阶段号走到头）</li>
     *   <li>{@code sugar_heart} 任务已完成（第 9 步的任务本身做完了）</li>
     * </ol>
     */
    private static boolean unlockedFinalChapter(Player player) {
        if (player == null) return false;
        String name = player.getName();
        try {
            if (AscensionPathScript.stageOf(name) >= FINAL_CHAPTER_STAGE) return true;
        } catch (Throwable ignored) {
            // 读不到阶段就退回任务判定
        }
        try {
            return QuestsScript.hasCompletedTask(name, FINAL_CHAPTER_TASK);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 被门禁拦下时的提示。 */
    private static void warnLocked(Player player) {
        player.sendMessage("§4§l末章尚未开启");
        player.sendMessage("§7需要先走完 §f升维之路·其九（获取糖心）§7，才能翻阅第三页。");
        try {
            player.playSound(player.getLocation(), "entity.villager.no", 1.0f, 1.0f);
        } catch (Throwable ignored) {
            // 音效失败不影响拦截
        }
    }

    /**
     * 未解锁时的「下一页」替代按钮：鞘翅 + 解锁条件说明。
     *
     * <p>用自绘物品而不是标准箭头，是为了让玩家<b>在点之前</b>就知道第三页锁着、
     * 以及怎么解锁 —— 而不是点一下弹个错误提示。</p>
     */
    private static ItemStack lockedNextButton() {
        ItemStack item = new ItemStack(Material.ELYTRA);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName("§4§l末章 · 尚未开启");
            meta.setLore(List.of(
                    "§8第三页被封锁着",
                    "",
                    "§7解锁条件：",
                    "§f  走完 §e升维之路·其九",
                    "§f  任务：§e获取糖心",
                    "",
                    "§8完成后此处会变回正常的翻页箭头"));
            item.setItemMeta(meta);
        }
        try {
            Stacks.glow(item);
        } catch (Throwable ignored) {
            // 发光失败不影响可用性
        }
        return item;
    }

    /** 这一页是否属于需要门票的末章。 */
    private boolean isGatedPage(int page) {
        return gatesFinalChapter() && page >= FINAL_CHAPTER_PAGE;
    }

    @FunctionalInterface
    public interface Click {
        void run(Player p, PlayerProfile profile, SlimefunGuideMode mode);
    }

    /** 页面条目：展示物 + 点击行为（null = 纯装饰）+ 排序 tier。 */
    private record Entry(ItemStack display, Click onClick, int tier) {}

    private final String title;
    private final List<Entry> entries = new ArrayList<>();

    /**
     * 每个玩家在本组最后停留的页码。
     *
     * <p><b>为什么必须自己记</b>：Slimefun 的 {@code SurvivalSlimefunGuide#openItemGroup}
     * 对 {@code FlexItemGroup} 直接调 {@code flex.open(player, profile, mode)}——
     * <b>page 参数在这一步被丢弃</b>（字节码实证：{@code instanceof FlexItemGroup} 分支
     * 只传三个参数）。而 {@code GuideHistory.goBack()} 走的正是
     * {@code openItemGroup(profile, group, entry.getPage())}，
     * 所以「在第 3 页进入子分类 → 点返回」时，页码在到达 {@link #open} 之前就没了，
     * 表现为永远回到第 1 页。页码只能由本类按玩家记住。</p>
     *
     * <p>只有「从别处返回」才恢复页码；从主菜单全新进入仍是第 1 页
     * （判据：{@code openMainMenu} 会 {@code history.clear()}，
     * 所以 {@code open} 时 history 为空即为全新进入）。条目变少时由
     * {@link #openPage} 自动钳制到有效范围。</p>
     */
    private final Map<UUID, Integer> lastPage = new ConcurrentHashMap<>();

    /** 全部实例：页码表是实例字段，退出清理需要遍历所有已注册的组。 */
    private static final Set<TTNestedGroup> INSTANCES = ConcurrentHashMap.newKeySet();

    /** 退出清理监听器是否已注册（幂等）。 */
    private static volatile boolean quitHookRegistered;

    /**
     * 注册「玩家退出时清掉页码记录」的监听器（幂等，多实例共享一个监听器）。
     *
     * <p>{@link #lastPage} 每访问过一个玩家就留一条，长期运行会随玩家数缓慢增长；
     * 玩家退出后其 UUID 不会再出现在本组页面里，直接丢掉即可。
     * 注册失败（插件未就绪）只记一条日志，不影响翻页功能本身。</p>
     */
    private static synchronized void registerQuitHook() {
        if (quitHookRegistered) return;
        quitHookRegistered = true;
        try {
            Bukkit.getPluginManager().registerEvents(new Listener() {
                @EventHandler
                public void onQuit(PlayerQuitEvent e) {
                    UUID id = e.getPlayer().getUniqueId();
                    for (TTNestedGroup g : INSTANCES) {
                        g.lastPage.remove(id);
                    }
                }
            }, TT.plugin);
        } catch (Throwable t) {
            TT.log("[翻页] 退出清理监听器注册失败（页码记录将长期保留）: " + t);
        }
    }

    public TTNestedGroup(NamespacedKey key, ItemStack display, int tier, String title) {
        super(key, display, tier);
        this.title = title;
        INSTANCES.add(this);
        registerQuitHook();
    }

    /** 追加一个页面条目（GroupLoader 按 yml 顺序调用；tier 为排序键）。 */
    public void addEntry(int tier, ItemStack display, Click onClick) {
        entries.add(new Entry(display, onClick, tier));
    }

    /** 主界面可见（Flex 组由 fork 指南按本判定收集）。 */
    @Override
    public boolean isVisible(Player p, PlayerProfile profile, SlimefunGuideMode mode) {
        return !entries.isEmpty();
    }

    @Override
    public void open(Player p, PlayerProfile profile, SlimefunGuideMode mode) {
        int page = 1;
        try {
            // 判据来自 Slimefun 字节码：openMainMenu 会 history.clear()。
            //   size == 0 → 从主菜单全新进入 → 第 1 页
            //   size > 0  → 由 goBack 回来（父级条目仍在）→ 恢复上次停留的页
            if (profile.getGuideHistory().size() > 0) {
                Integer last = lastPage.get(p.getUniqueId());
                if (last != null) page = last;
            }
        } catch (Throwable ignored) {
            // 读不到历史就按第 1 页
        }
        // 恢复到的页码也要过门禁：限制生效前到过第三页的玩家，重新打开时不能直接落进去
        if (isGatedPage(page) && !unlockedFinalChapter(p)) {
            page = FINAL_CHAPTER_PAGE - 1;
            lastPage.put(p.getUniqueId(), page);
        }
        openPage(p, profile, mode, page);
    }

    private void openPage(Player p, PlayerProfile profile, SlimefunGuideMode mode, int page) {
        // 按 tier 升序（RSC：sorted(comparingInt(getDisplayTier))）
        List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort((a, b) -> Integer.compare(a.tier(), b.tier()));
        int validCount = sorted.size();
        int pages = Math.max(1, (validCount + PER_PAGE - 1) / PER_PAGE);
        final int pg = Math.max(1, Math.min(pages, page));
        // 记住实际停留的页：Slimefun 不给 open() 传页码，返回时靠这里恢复
        lastPage.put(p.getUniqueId(), pg);

        try {
            profile.getGuideHistory().add(this, pg);
        } catch (Throwable ignored) {
            // 历史记录失败不影响打开
        }

        ChestMenu menu = new ChestMenu(title);
        try {
            menu.setEmptySlotsClickable(false);
        } catch (Throwable ignored) {
            // 老版本无此方法则跳过
        }
        try {
            // Slimefun 标准头部（第 1 行：返回/设置/搜索）
            var guide = Slimefun.getRegistry().getSlimefunGuide(mode);
            if (guide instanceof SurvivalSlimefunGuide survival) {
                survival.createHeader(p, profile, menu);
            }
        } catch (Throwable ignored) {
            // 头部失败不影响内容
        }

        // slot 1：返回按钮（RSC 双语义：无历史→主菜单；有历史→goBack；Shift+左键→主菜单）
        menu.addItem(1, ChestMenuUtils.getBackButton(p), (pl, s, item, action) -> {
            var history = profile.getGuideHistory();
            try {
                if (history.size() <= 1 || action.isShiftClicked()) {
                    SlimefunGuide.openMainMenu(profile, mode, history.getMainMenuPage());
                    return false;
                }
                history.goBack((SurvivalSlimefunGuide) Slimefun.getRegistry().getSlimefunGuide(mode));
            } catch (Throwable err) {
                SlimefunGuide.openMainMenu(profile, mode, 1);
            }
            return false;
        });

        // 内容区 slot 9-44：按 tier 排序后顺序填充
        int start = (pg - 1) * PER_PAGE;
        for (int i = 0; i < PER_PAGE; i++) {
            int idx = start + i;
            if (idx >= validCount) break;
            Entry e = sorted.get(idx);
            int slot = CONTENT_START + i;
            menu.addItem(slot, e.display());
            Click click = e.onClick();
            if (click != null) {
                menu.addMenuClickHandler(slot, (pl, s2, item, action) -> {
                    click.run(pl, profile, mode);
                    return false;
                });
            } else {
                // 装饰条目：ChestMenu 默认点击会把物品拿走，必须挂空处理器
                menu.addMenuClickHandler(slot, ChestMenuUtils.getEmptyClickHandler());
            }
        }

        // 上一页 / 下一页（RSC 固定槽位 46 / 52，永远画；越界点击原地重开）
        menu.addItem(PREV_SLOT, ChestMenuUtils.getPreviousButton(p, pg, pages),
                (pl, s, item, action) -> {
                    if (pg > 1) openPage(pl, profile, mode, pg - 1);
                    return false;
                });

        // 末章门票：没走完升维之路第 9 步时，把「下一页」换成鞘翅锁按钮
        boolean nextLocked = pg < pages && isGatedPage(pg + 1) && !unlockedFinalChapter(p);
        menu.addItem(NEXT_SLOT,
                nextLocked ? lockedNextButton() : ChestMenuUtils.getNextButton(p, pg, pages),
                (pl, s, item, action) -> {
                    if (pg >= pages) return false;
                    int target = pg + 1;
                    // 点击时再判一次：开界面到点击之间玩家可能刚好完成了第 9 步
                    if (isGatedPage(target) && !unlockedFinalChapter(pl)) {
                        warnLocked(pl);
                        return false;
                    }
                    openPage(pl, profile, mode, target);
                    return false;
                });

        menu.open(p);
    }

    /** 构造兜底展示物品（根组展示解析失败时用）。 */
    public static ItemStack fallbackDisplay(String name) {
        ItemStack it = new ItemStack(Material.CHEST);
        ItemMeta meta = it.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(ChatColor.translateAlternateColorCodes('&', "&d&l" + name));
            it.setItemMeta(meta);
        }
        return it;
    }

    @Override
    public String toString() {
        return "TTNestedGroup(" + getKey().getKey() + ", entries=" + entries.size() + ")";
    }
}
