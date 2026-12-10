package com.tangran.tangrantech.native_scripts.daofa;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.items.ScriptMachineItem;
import com.tangran.tangrantech.native_scripts.NativeLifecycleScript;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import me.mrCookieSlime.CSCoreLibPlugin.general.Inventory.ChestMenu;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * 「道法/自动太虚枢机」的原生实现（对应 {@code scripts/道法/自动太虚枢机.js}）。
 *
 * <p>为「命轨织机」{@code TR_MGZJ} 提供自动化的「捕捞」玩法：第 5 格（槽位 4）放一枚
 * {@code TR_MGXX}（命轨星屑），机器每 <b>5 秒</b>推进 20%（5 格进度条逐格点亮，每次挑一个
 * 音效池音色播放），满 5 格即 <b>25 秒</b>完成一次，消耗一枚输入，
 * 并按 30% 概率产出 4 个 {@code TR_TXSJ}（太虚枢机），否则产出 4 个随机原版物品，
 * 结果堆叠进 9~44 号输出槽。</p>
 *
 * <p>与原脚本的差异（改进而非改行为）：</p>
 * <ul>
 *   <li>原脚本靠 RSC 的 {@code onPlace}/{@code onBreak} 钩子为每台机器起一个
 *       {@code runTaskTimer(0, 20)} 任务。这种做法的副作用是：<b>服务器重启后，
 *       已经放置好的机器再也不会恢复进度</b>（任务丢了，且没有任何补挂逻辑）。</li>
 *   <li>本实现改走 {@link ScriptMachineItem} 每刻回调的 {@code tick}，用<b>按坐标维护的时间戳</b>
 *       （{@link System#currentTimeMillis()}）做节流，每 {@code STEP_INTERVAL_MS}（5 秒）推进一段。
 *       早期版本用「tick 调用次数 % 20」对齐原 {@code delay=0, period=20}，但那个换算依赖
 *       「机器每秒恰好被 tick 20 次」，tick 频率一变实际耗时就会漂移（表现为单次工作时间变长）。
 *       改用墙钟后既是固定 25 秒，也天然免疫重启、随机器被破坏/区块卸载而停止。</li>
 *   <li>仍额外挂一个 {@link BlockBreakEvent} 监听，只为清理状态表，避免长跑服内存缓慢增长。</li>
 * </ul>
 */
public final class AutoTaixuHubScript implements NativeLifecycleScript {

    /** 机器内部逻辑用的常量（与原脚本一致；机器 id 仅作注释参考，实际由绑定关系决定）。 */
    private static final int INPUT_SLOT = 4;
    private static final String INPUT_ID = "TR_MGXX";
    private static final String OUTPUT_ID = "TR_TXSJ";
    /** 进度条槽位（内容侧 menus.yml 的 Tr_mgzj 也把 8 号槽配成了 progressbar）。 */
    private static final int PROGRESS_SLOT = 49;

    /** 输出槽区间：9 ~ 44（闭区间）。 */
    private static final int OUTPUT_SLOT_FROM = 9;
    private static final int OUTPUT_SLOT_TO = 44;

    /** 进度上限（格），同时也是「一次工作分成几段」。 */
    private static final int PROGRESS_MAX = 5;

    /**
     * 每段（一次 20%）的真实毫秒数。
     *
     * <p>一次完整工作 = {@link #PROGRESS_MAX} × 该值 = <b>25 秒</b>，
     * 也就是每 5 秒推进 20%、5 格进度条逐格点亮。</p>
     *
     * <p><b>为什么按墙钟而不是按 tick 计数</b>：原实现用「tick 调用次数 %
     * {@code PERIOD}」计时，前提是机器每秒恰好被 tick 20 次。一旦服务端
     * tick 频率、区块加载状态或 Slimefun 的机器调度节奏变化，实际耗时就会漂移
     * （表现就是「单次工作时间太长」）。改用 {@link System#currentTimeMillis()}
     * 后，无论 tick 快慢，每段都严格是 5 秒。</p>
     */
    private static final long STEP_INTERVAL_MS = 5000L;

    /** 产出太虚枢机的概率；其余情况产随机原版物。 */
    private static final double TXSJ_CHANCE = 0.3;
    /** 每次产出的数量（两种产出都是 4）。 */
    private static final int OUTPUT_AMOUNT = 4;

    /** 进度条上的格子数。 */
    private static final int BAR_LENGTH = 5;

    private static final String[] FISHING_SOUNDS = {
            "entity.fishing_bobber.throw",
            "entity.fishing_bobber.splash",
            "entity.fishing_bobber.retrieve",
    };

    private static final Random RANDOM = new Random();

    /**
     * 位置 key → 上一段的开始时间（毫秒）。
     *
     * <p>存在 = 这轮工作已在运行；不存在 = 空闲，等输入槽放料才起步。
     * 用 {@code null} 与「0 毫秒」区分空闲和运行，避免 0% 与未开始混淆。</p>
     */
    private static final ConcurrentHashMap<String, Long> LAST_STEP = new ConcurrentHashMap<>();
    /** 位置 key → 当前进度（0..5）。 */
    private static final ConcurrentHashMap<String, Integer> PROGRESS = new ConcurrentHashMap<>();

    /**
     * BlockMenu → 位置 key（{@link #keyOf} 的记忆化）。
     *
     * <p>每 tick 现拼 {@code 世界名:x:y:z} 字符串曾是本脚本第二大开销（spark 2600ms）；
     * 菜单实例与机器方块同生命周期，弱引用表记忆化后拼串 + 字符串哈希都只做一次，
     * 机器拆除后条目随之回收。</p>
     */
    private static final Map<BlockMenu, String> KEYS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** 已挂「打开界面即渲染」钩子的菜单（防重复注册）。 */
    private static final Set<BlockMenu> OPEN_HOOKS =
            Collections.newSetFromMap(new WeakHashMap<>());

    /** 位置 key → 上次渲染到界面的进度。相同值不重建 meta（每 tick 全量重建曾是最大开销）。 */
    private static final Map<String, Integer> RENDERED = new ConcurrentHashMap<>();

    /** 可作为物品的原版材质池，首次使用时构建。 */
    private static volatile List<Material> allItems;

    @Override
    public Object invoke(String fn, Object... args) {
        if (!"tick".equals(fn) || args.length == 0) return null;
        if (!(args[0] instanceof ScriptMachineItem.TickInfo info)) return null;

        try {
            BlockMenu menu = info.menu();
            if (menu == null) return null;

            installOpenHook(menu);
            String key = keyOf(menu);
            // BlockMenu.getLocation() 返回内部字段引用（不新建对象），比 block.getLocation() 便宜
            Location loc = menu.getLocation();
            long now = System.currentTimeMillis();
            int progress = PROGRESS.getOrDefault(key, 0);

            // 上一轮因为输出槽满而卡在最后一格：每拍都重试，不受 5 秒节流限制，
            // 否则玩家取完货还要再等 5 秒才出产物。
            if (progress >= PROGRESS_MAX) {
                finish(key, loc, menu);
                return null;
            }

            Long last = LAST_STEP.get(key);
            if (last == null) {
                // 空闲态：输入槽有命轨星屑才记下起点（此刻 0%，第一次 20% 在 5 秒后）
                if (!isInput(menu.getItemInSlot(INPUT_SLOT))) {
                    renderIfViewed(menu, key, 0);
                    return null;
                }
                LAST_STEP.put(key, now);
                renderIfViewed(menu, key, 0);
                return null;
            }

            // 运行中：每满 STEP_INTERVAL_MS 推进一段（20%）
            if (now - last < STEP_INTERVAL_MS) return null;
            LAST_STEP.put(key, now);

            progress++;
            PROGRESS.put(key, progress);
            renderIfViewed(menu, key, progress);
            // 每完成 20% 从音效池里随机挑一个播放
            playFishingSound(loc);

            if (progress >= PROGRESS_MAX) {
                finish(key, loc, menu);
            }
        } catch (Throwable t) {
            TT.log("自动太虚枢机 tick 出错: " + t);
        }
        return null;
    }

    /**
     * 结算一次工作：塞产出、扣输入、进度清零。
     *
     * <p>输出槽满（{@link #addToOutput} 返回 false）时<b>不扣输入</b>、保持满格进度条，
     * 由下一拍重试 —— 原顺序（先扣输入）会把命轨星屑吞掉且产出蒸发。</p>
     */
    private static void finish(String key, Location loc, BlockMenu menu) {
        ItemStack out = randomOutputStack();
        if (out != null && addToOutput(menu, out)) {
            consumeInput(menu);
            PROGRESS.put(key, 0);
            LAST_STEP.remove(key);          // 清零起点，下一轮重新计时
            renderIfViewed(menu, key, 0);
            try {
                loc.getWorld().playSound(loc.clone().add(0.5, 0.5, 0.5),
                        "entity.experience_orb.pickup", 1.0f, 1.5f);
            } catch (Throwable ignored) {
                // 音效失败忽略
            }
        } else {
            // 输出满（或产出异常）：不扣输入、保持满进度，等玩家取货后重试
            PROGRESS.put(key, PROGRESS_MAX);
            renderIfViewed(menu, key, BAR_LENGTH);
        }
    }

    /** 菜单的位置 key（{@link #KEYS} 记忆化；菜单实例与方块同生命周期）。 */
    private static String keyOf(BlockMenu menu) {
        String key = KEYS.get(menu);
        if (key == null) {
            key = locKey(menu.getLocation());
            KEYS.put(menu, key);
        }
        return key;
    }

    /** 位置 key（世界名 + 整数坐标）。 */
    private static String locKey(Location loc) {
        return loc.getWorld().getName() + ':' + loc.getBlockX() + ':'
                + loc.getBlockY() + ':' + loc.getBlockZ();
    }

    /**
     * 给菜单挂「打开界面即渲染」钩子（本体 {@link ChestMenu#addMenuOpeningHandler}），
     * 每台机器只挂一次。
     *
     * <p>渲染改为<b>只在有玩家看着界面时发生</b>（spark 实测每 tick 全量重建
     * setItemMeta + 文本反序列化占 2.8% 线程时间，且绝大多数时刻没人看）；
     * 打开的瞬间由本钩子立即渲染一次，之后开着界面时由 tick 按「进度变化才重建」刷新。</p>
     */
    private static void installOpenHook(BlockMenu menu) {
        if (!OPEN_HOOKS.add(menu)) return;
        menu.addMenuOpeningHandler(player -> {
            try {
                String key = keyOf(menu);
                renderNow(menu, key, PROGRESS.getOrDefault(key, 0));
            } catch (Throwable ignored) {
                // 打开时渲染失败不影响机器工作
            }
        });
    }

    /** 随机挑一个钓鱼浮标音效播放。 */
    private static void playFishingSound(Location loc) {
        try {
            String sound = FISHING_SOUNDS[RANDOM.nextInt(FISHING_SOUNDS.length)];
            loc.getWorld().playSound(loc.clone().add(0.5, 0.5, 0.5), sound, 0.8f, 1.0f);
        } catch (Throwable ignored) {
            // 音效失败忽略
        }
    }

    /** 按 id 取粘液物品的拷贝；未注册返回 null。 */
    private static ItemStack sfStack(String id) {
        try {
            SlimefunItem sf = SlimefunItem.getById(id);
            if (sf == null) sf = SlimefunItem.getById(id.toUpperCase(Locale.ROOT));
            if (sf == null) sf = SlimefunItem.getById(id.toLowerCase(Locale.ROOT));
            return sf == null ? null : sf.getItem().clone();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 物品是否为命轨星屑。 */
    private static boolean isInput(ItemStack item) {
        if (item == null || item.getType().isAir()) return false;
        try {
            SlimefunItem sf = SlimefunItem.getByItem(item);
            if (sf == null) return false;
            return INPUT_ID.equalsIgnoreCase(sf.getId());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 有玩家看着界面才渲染；进度与上次相同则跳过（不重建 meta）。 */
    private static void renderIfViewed(BlockMenu menu, String key, int progress) {
        try {
            if (!menu.hasViewer()) return;
            Integer last = RENDERED.get(key);
            if (last != null && last == progress) return;
            renderNow(menu, key, progress);
        } catch (Throwable ignored) {
            // 渲染跳过失败不影响主流程
        }
    }

    /** 无条件渲染（打开界面的瞬间 / 进度变化的下一次 tick 调用）。 */
    private static void renderNow(BlockMenu menu, String key, int progress) {
        try {
            RENDERED.put(key, progress);
            render(menu, progress);
        } catch (Throwable ignored) {
            // 渲染失败不影响主流程
        }
    }

    /** 渲染第 49 格的进度条（屏障 + 名称 + 5 格条形 lore）。 */
    private static void render(BlockMenu menu, int progress) {
        try {
            ItemStack it = new ItemStack(Material.BARRIER);
            ItemMeta meta = it.getItemMeta();
            if (meta == null) return;

            net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer ser =
                    net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
                            .legacySection();
            meta.displayName(ser.deserialize("§b捕捞中..."));

            StringBuilder bars = new StringBuilder();
            for (int i = 0; i < BAR_LENGTH; i++) {
                bars.append(i < progress ? "§a▮" : "§7▮");
            }
            meta.lore(Collections.singletonList(ser.deserialize(bars.toString())));
            it.setItemMeta(meta);

            menu.replaceExistingItem(PROGRESS_SLOT, it);
        } catch (Throwable ignored) {
            // 进度条刷新失败不影响主流程
        }
    }

    /**
     * 把产出塞进输出槽：先并入同类堆叠，再找第一个空槽；全部放下返回 true。
     *
     * <p>部分合并不会丢数量：同类堆叠装不下的部分继续找后续槽位/空槽，放不下才整体
     * 返回 false（由调用方决定不扣输入）。原实现一次合并后直接 return，同类堆叠
     * 剩余空间装不下整个堆叠时（如 63 + 4）多出的几个会静默蒸发。</p>
     */
    private static boolean addToOutput(BlockMenu menu, ItemStack stack) {
        try {
            if (stack == null) return false;
            ItemStack remain = stack.clone();

            for (int slot = OUTPUT_SLOT_FROM; slot <= OUTPUT_SLOT_TO && remain.getAmount() > 0; slot++) {
                ItemStack old = menu.getItemInSlot(slot);
                if (old == null || !old.isSimilar(remain)) continue;
                int space = old.getMaxStackSize() - old.getAmount();
                if (space <= 0) continue;
                int add = Math.min(remain.getAmount(), space);
                old.setAmount(old.getAmount() + add);
                remain.setAmount(remain.getAmount() - add);
                menu.replaceExistingItem(slot, old);
            }
            for (int slot = OUTPUT_SLOT_FROM; slot <= OUTPUT_SLOT_TO && remain.getAmount() > 0; slot++) {
                if (menu.getItemInSlot(slot) != null) continue;
                int put = Math.min(remain.getAmount(), remain.getMaxStackSize());
                ItemStack placing = remain.clone();
                placing.setAmount(put);
                menu.replaceExistingItem(slot, placing);
                remain.setAmount(remain.getAmount() - put);
            }
            return remain.getAmount() <= 0;
        } catch (Throwable ignored) {
            // 输出满/槽位异常
            return false;
        }
    }

    /** 消耗一枚命轨星屑。 */
    private static void consumeInput(BlockMenu menu) {
        try {
            ItemStack input = menu.getItemInSlot(INPUT_SLOT);
            if (!isInput(input)) return;
            if (input.getAmount() <= 1) {
                menu.replaceExistingItem(INPUT_SLOT, null);
            } else {
                input.setAmount(input.getAmount() - 1);
                menu.replaceExistingItem(INPUT_SLOT, input);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    /** 随机产出：30% 太虚枢机 ×4，否则随机原版物品 ×4。 */
    private static ItemStack randomOutputStack() {
        try {
            if (RANDOM.nextDouble() < TXSJ_CHANCE) {
                ItemStack stack = sfStack(OUTPUT_ID);
                if (stack != null) stack.setAmount(OUTPUT_AMOUNT);
                return stack;
            }
            List<Material> all = allItems();
            if (all.isEmpty()) return null;
            ItemStack stack = new ItemStack(all.get(RANDOM.nextInt(all.size())));
            stack.setAmount(OUTPUT_AMOUNT);
            return stack;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 全部可作为物品的材质（首次构建一次）。 */
    private static List<Material> allItems() {
        List<Material> cached = allItems;
        if (cached != null) return cached;
        List<Material> tmp = new ArrayList<>();
        for (Material m : Material.values()) {
            try {
                if (m.isItem() && m != Material.AIR) tmp.add(m);
            } catch (Throwable ignored) {
                // 已移除的材质跳过
            }
        }
        allItems = tmp;
        return tmp;
    }

    @Override
    public Iterable<Listener> listeners() {
        return Collections.singletonList(new BreakListener());
    }

    /** 机器被破坏时清掉该坐标的状态，避免长跑服状态表无限增长。 */
    private static final class BreakListener implements Listener {

        @EventHandler(priority = EventPriority.MONITOR)
        public void onBreak(BlockBreakEvent event) {
            try {
                World world = event.getBlock().getWorld();
                Location loc = event.getBlock().getLocation();
                String key = world.getName() + ':' + loc.getBlockX() + ':'
                        + loc.getBlockY() + ':' + loc.getBlockZ();
                LAST_STEP.remove(key);
                PROGRESS.remove(key);
            } catch (Throwable ignored) {
                // 忽略
            }
        }
    }

    /** 供调试/卸载使用。 */
    public static void shutdown() {
        LAST_STEP.clear();
        PROGRESS.clear();
    }
}
