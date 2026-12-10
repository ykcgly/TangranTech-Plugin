package com.tangran.tangrantech.native_scripts.portal;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.items.ScriptMachineItem;
import com.tangran.tangrantech.machines.geo.GeoChunkTable;
import com.tangran.tangrantech.machines.geo.GeoDeposits;
import com.tangran.tangrantech.machines.geo.GeoResource;
import com.tangran.tangrantech.machines.geo.GeoResourcesLoader;
import com.tangran.tangrantech.machines.geo.ProbeIndex;
import com.tangran.tangrantech.native_scripts.NativeLifecycleScript;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.core.attributes.EnergyNetComponent;
import java.util.ArrayList;
import java.util.List;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * 「传送门/地形探测器」的原生实现（{@code machines.yml} 里的 {@code Tr_dxtcq}）。
 *
 * <h2>它做什么</h2>
 * <ol>
 *   <li>放置成方块、接电（容量 5000 J，每秒耗 500 J）；</li>
 *   <li><b>通电后右键打开探测界面</b>（仿 Slimefun 本体 GEO 采矿机的资源列表）：
 *       每种矿占一格，lore 显示该区块的储量；</li>
 *   <li><b>首次打开 = 给所在区块建账</b>：随机生成储量写入 {@code probe_index.db}，
 *       之后探测 / 开采全部读这份库——生成一次，永久一致。</li>
 * </ol>
 *
 * <h2>归属只影响「谁能在开凿者里选它」</h2>
 * <p>方块本身不设破坏保护 —— 和有权限的玩家能拆 Slimefun 的 GPS 发射器一个道理。
 * 探测器的 {@code probe_owner} 只用来回答「谁能把这台探测器挂进自己的开凿者」。</p>
 *
 * <h2>为什么界面是临时构建的</h2>
 * <p>内容取决于「方块所在区块」，同一个方块换位置结论就变，没有持久化的意义。
 * 所以每次右键现建一个 54 格箱子，搭配一个只读 holder 拦下所有点击（不让玩家拿走图标）。</p>
 */
public final class TerrainProbeScript implements NativeLifecycleScript {

    /** 目标方块 id（machines.yml 里的键，大写比较）。 */
    private static final String ITEM_ID = "TR_DXTCQ";

    /** 满电电量（与 yml 的 energy.capacity 一致）。 */
    private static final int CAPACITY = 5000;

    /** 每秒耗电。 */
    private static final int ENERGY_PER_SECOND = 500;

    /** BlockData 里记「上次结算耗电的毫秒时间戳」。 */
    private static final String DATA_LAST_CHARGE = "PROBE_LAST_CHARGE";

    /** BlockData 里记「探测器归属 UUID」。 */
    private static final String DATA_OWNER = "probe_owner";

    /** 界面尺寸。 */
    private static final int MENU_SIZE = 54;

    /** 关闭按钮槽位。 */
    private static final int CLOSE_SLOT = 49;

    /** 聊天/标题前缀。 */
    private static final String PREFIX = "§8[§b地形探测器§8] ";

    private static final ItemStack FILLER = named(Material.GRAY_STAINED_GLASS_PANE, "§8", List.of());
    private static final ItemStack CLOSE = named(Material.BARRIER, "§c§l关闭", List.of());

    public TerrainProbeScript() {}

    @Override
    public Iterable<Listener> listeners() {
        return List.of(new ProbeMenuListener(), new ProbeIndexListener(), new ProbeGate());
    }

    // ==================================================================
    // 入口
    // ==================================================================

    @Override
    public Object invoke(String fn, Object... args) {
        if ("tick".equals(fn)) {
            if (args.length == 0 || !(args[0] instanceof ScriptMachineItem.TickInfo info)) return null;
            try {
                tickCharge(info.block());
            } catch (Throwable t) {
                TT.log("[地形探测器] 耗电结算异常: " + t);
            }
            return null;
        }
        if ("onUse".equals(fn)) {
            if (args.length == 0 || !(args[0] instanceof PlayerInteractEvent event)) return Boolean.FALSE;
            try {
                return handleUse(event) ? Boolean.TRUE : Boolean.FALSE;
            } catch (Throwable t) {
                TT.log("[地形探测器] 右键处理异常: " + t);
                return Boolean.FALSE;
            }
        }
        return null;
    }

    // ==================================================================
    // 耗电
    // ==================================================================

    private static void tickCharge(Block block) {
        SlimefunItem sf = safeCheck(block);
        if (!(sf instanceof EnergyNetComponent net)) return;

        Location loc = block.getLocation();
        long now = System.currentTimeMillis();

        long last = readLong(block, DATA_LAST_CHARGE, 0L);
        if (last <= 0) {
            writeLong(block, DATA_LAST_CHARGE, now);      // 首刻只记时间戳
            return;
        }
        long elapsed = now - last;
        if (elapsed < 1000L) return;

        int seconds = (int) (elapsed / 1000L);
        int charge = net.getCharge(loc);
        int deduct = Math.min(charge, seconds * ENERGY_PER_SECOND);
        if (deduct > 0) net.setCharge(loc, charge - deduct);

        writeLong(block, DATA_LAST_CHARGE, last + seconds * 1000L);
    }

    private static int chargeOf(Block block) {
        SlimefunItem sf = safeCheck(block);
        if (sf instanceof EnergyNetComponent net) {
            try {
                return net.getCharge(block.getLocation());
            } catch (Throwable ignored) {
                return -1;
            }
        }
        return -1;
    }

    // ==================================================================
    // 右键 → 打开探测界面
    // ==================================================================

    private static boolean handleUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return false;
        Block block = event.getClickedBlock();
        if (block == null) return false;

        SlimefunItem sf = safeCheck(block);
        if (sf == null || !ITEM_ID.equalsIgnoreCase(sf.getId())) return false;

        Player player = event.getPlayer();
        event.setCancelled(true);

        // 归属：只影响「谁能在开凿者里选它」，不限制探测本身
        if (!checkOwner(block, player)) return true;

        int charge = chargeOf(block);
        if (charge <= 0) {
            player.sendMessage(PREFIX + "§c未通电。§7需要接入电网并充能"
                    + "（容量 " + CAPACITY + " J，每秒耗 " + ENERGY_PER_SECOND + " J）");
            return true;
        }
        if (GeoResourcesLoader.isEmpty()) {
            player.sendMessage(PREFIX + "§c本服没有配置任何矿脉资源（geo_resources.yml 为空）。");
            return true;
        }

        // 补录索引：老方块可能没经过 BlockPlaceEvent（比如这次更新前放的）
        ProbeIndex.record(player.getUniqueId().toString(), block.getLocation());

        // 首次打开 = 给所在区块建账：随机生成储量并落库，之后探测 / 开采只读这份
        GeoChunkTable.Table table = GeoDeposits.ensure(block.getLocation());
        Inventory inv = buildMenu(player, block, table, charge);

        // 延后 1 tick 打开：让 Slimefun 先把该方块的空 BlockMenu 处理完，
        // 否则会被它覆盖回装饰界面（同一 tick 内的打开顺序不可控）
        Bukkit.getScheduler().runTask(TT.plugin(), () -> {
            if (player.isOnline()) player.openInventory(inv);
        });
        return true;
    }

    /** 构建探测界面：每种矿占一格，lore 写该区块储量。 */
    private static Inventory buildMenu(Player player, Block block, GeoChunkTable.Table table, int charge) {
        int cx = block.getX() >> 4;
        int cz = block.getZ() >> 4;
        ProbeMenu holder = new ProbeMenu(block.getLocation(), cx, cz);
        Inventory inv = Bukkit.createInventory(holder, MENU_SIZE,
                legacy("§8地形探测器 §7· 区块 [" + cx + ", " + cz + "]"));
        holder.inventory = inv;

        // 底纹
        for (int i = 0; i < MENU_SIZE; i++) inv.setItem(i, FILLER);
        inv.setItem(CLOSE_SLOT, CLOSE);

        if (table.isEmpty()) {
            inv.setItem(22, named(Material.BARRIER, "§c这个区块没有探测到矿脉",
                    List.of("§7换个区块再试试")));
            return inv;
        }

        // 资源按储量降序（玩家最关心的在前），最多填 45 格
        List<GeoChunkTable.Deposit> list = new ArrayList<>(table.deposits());
        list.sort((a, b) -> Integer.compare(b.amount(), a.amount()));

        int slot = 0;
        for (GeoChunkTable.Deposit d : list) {
            if (slot >= CLOSE_SLOT) break;
            ItemStack icon = d.resource().display();
            if (icon == null) icon = named(Material.STONE, d.resource().name(), List.of());
            icon = icon.clone();
            icon.setAmount(1);

            int mined = ProbeIndex.minedOf(block.getWorld().getName(), cx, cz, d.resource().id());
            int remain = Math.max(0, d.amount() - mined);

            ItemMeta meta = icon.getItemMeta();
            if (meta != null) {
                meta.setDisplayName(legacy(d.resource().name()));
                List<String> lore = new ArrayList<>();
                lore.add(legacy("§7剩余储量：§e" + remain + " §8/ §7总计 §f" + d.amount()));
                lore.add(legacy("§7已采走：§f" + mined));
                lore.add(legacy("§7单次开采：§f1 §7个"));
                lore.add(legacy("§8资源 id：" + d.resource().id()));
                if (remain <= 0) lore.add(legacy("§c已采完"));
                meta.setLore(lore);
                icon.setItemMeta(meta);
            }
            inv.setItem(slot++, icon);
        }

        // 页脚信息
        int remainTotal = 0;
        for (GeoChunkTable.Deposit d : table.deposits()) {
            remainTotal += Math.max(0,
                    d.amount() - ProbeIndex.minedOf(block.getWorld().getName(), cx, cz, d.resource().id()));
        }
        inv.setItem(45, named(Material.PAPER, "§7区块概览", List.of(
                legacy("§7区块坐标：§f[" + cx + ", " + cz + "]"),
                legacy("§7矿脉种类：§f" + table.deposits().size()),
                legacy("§7剩余总计：§f" + remainTotal + " §8/ §7原始 §f" + table.total()))));
        inv.setItem(53, named(Material.REDSTONE, "§7电量", List.of(
                legacy("§7当前：§e" + charge + " §7/ §e" + CAPACITY + " J"),
                legacy("§7消耗：§e" + ENERGY_PER_SECOND + " J/s"))));
        return inv;
    }

    /** 探测界面的 holder（用来识别「这个箱子是不是我的」+ 记住所属区块）。 */
    public static final class ProbeMenu implements InventoryHolder {
        public final Location probeLoc;
        public final int chunkX;
        public final int chunkZ;
        Inventory inventory;

        ProbeMenu(Location probeLoc, int chunkX, int chunkZ) {
            this.probeLoc = probeLoc;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    /**
     * 未通电拦截：在 Slimefun 打开机器菜单<b>之前</b>把它掐掉。
     *
     * <p>为什么不能在 {@code onUse} 里拦：Slimefun 的 SlimefunItemInteractListener 是
     * 裸 {@code @EventHandler}（NORMAL、不看 PlayerInteractEvent 的取消标记），且它
     * 先于本插件注册——同优先级按注册顺序执行，右键事件走到脚本的
     * {@code setCancelled(true)} 时机器界面早就开出来了（先开界面、再弹提示）。</p>
     *
     * <p>干净的分界点：Slimefun 在 openMenu 之前会派发可取消的
     * {@link io.github.thebusybiscuit.slimefun4.api.events.PlayerRightClickEvent}，
     * {@code cancel()} 把 item/block 双置 DENY，rightClickBlock（内含菜单开启）
     * 整个跳过。本监听只在「探测器未通电」时取消它，通电流程不受影响。</p>
     */
    private static final class ProbeGate implements Listener {

        @EventHandler(priority = EventPriority.LOW)
        public void onRightClick(
                io.github.thebusybiscuit.slimefun4.api.events.PlayerRightClickEvent event) {
            try {
                var sfBlock = event.getSlimefunBlock();
                if (sfBlock.isEmpty() || !ITEM_ID.equalsIgnoreCase(sfBlock.get().getId())) return;
                Block block = event.getClickedBlock().orElse(null);
                if (block == null) return;
                if (chargeOf(block) <= 0) event.cancel();   // 未通电：菜单不开，只留提示
            } catch (Throwable ignored) {
                // 判定失败不拦截，走原有行为
            }
        }
    }

    /**
     * 放置 / 破坏时维护探测器索引。
     *
     * <p>放置事件里方块已经变成探测器，直接按 {@code BlockStorage.checkID} 判类型；
     * 破坏事件在方块消失前触发，也要先判断类型再删记录。</p>
     */
    private static final class ProbeIndexListener implements Listener {

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onPlace(org.bukkit.event.block.BlockPlaceEvent event) {
            try {
                // 用「手里那件物品」的粘液 id 判断，最可靠：
                // MONITOR 阶段 BlockStorage 未必已经写入，checkID 可能还是 null，
                // 那样探测器永远进不了索引（开凿者就只剩范围扫描这一条路）。
                SlimefunItem held = SlimefunItem.getByItem(event.getItemInHand());
                boolean isProbe = held != null && ITEM_ID.equalsIgnoreCase(held.getId());
                if (!isProbe) {
                    String id = BlockStorage.checkID(event.getBlockPlaced());
                    isProbe = id != null && ITEM_ID.equalsIgnoreCase(id);
                }
                if (!isProbe) return;

                String owner = event.getPlayer().getUniqueId().toString();
                ProbeIndex.record(owner, event.getBlockPlaced().getLocation());
                BlockStorage.addBlockInfo(event.getBlockPlaced(), DATA_OWNER, owner);
            } catch (Throwable ignored) {
                // 索引写失败不影响放置
            }
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onBreak(org.bukkit.event.block.BlockBreakEvent event) {
            try {
                String id = BlockStorage.checkID(event.getBlock());
                if (id == null || !ITEM_ID.equalsIgnoreCase(id)) return;
                ProbeIndex.remove(event.getBlock().getLocation());
            } catch (Throwable ignored) {
                // 同上
            }
        }
    }

    /** 只读：点什么都不让拿走，点关闭就关。 */
    private static final class ProbeMenuListener implements Listener {

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        public void onClick(InventoryClickEvent event) {
            if (!(event.getView().getTopInventory().getHolder() instanceof ProbeMenu menu)) return;
            // 顶部界面内一律取消；点自己背包也取消，避免 shift 搬运
            if (event.getRawSlot() < MENU_SIZE) {
                event.setCancelled(true);
                if (event.getRawSlot() == CLOSE_SLOT && event.getWhoClicked() instanceof Player p) {
                    p.closeInventory();
                }
            } else if (event.isShiftClick()) {
                event.setCancelled(true);
            }
        }

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        public void onDrag(InventoryDragEvent event) {
            if (!(event.getView().getTopInventory().getHolder() instanceof ProbeMenu)) return;
            for (int raw : event.getRawSlots()) {
                if (raw < MENU_SIZE) {
                    event.setCancelled(true);
                    return;
                }
            }
        }
    }

    // ==================================================================
    // 归属
    // ==================================================================

    private static boolean checkOwner(Block block, Player player) {
        String owner = readString(block, DATA_OWNER, null);
        if (owner == null || owner.isBlank()) {
            writeString(block, DATA_OWNER, player.getUniqueId().toString());
            player.sendMessage(PREFIX + "§7已将这台探测器的归属登记为 §f" + player.getName());
            return true;
        }
        if (owner.equalsIgnoreCase(player.getUniqueId().toString())) return true;
        player.sendMessage(PREFIX + "§c这不是你的地形探测器（归属另有其人）。");
        return false;
    }

    /** 探测器主人 UUID 字符串；没记过返回 null。 */
    public static String ownerOf(Block block) {
        return readString(block, DATA_OWNER, null);
    }

    // ==================================================================
    // 给开凿者用的静态接口
    // ==================================================================

    /** 探测器是否处于「通电」状态。 */
    public static boolean isPowered(Block block) {
        return chargeOf(block) > 0;
    }

    /** 探测器所在区块的储量表（只读已入库账本；没探测过为空）。 */
    public static GeoChunkTable.Table tableOf(Block block) {
        return GeoDeposits.read(block.getLocation());
    }

    /** 资源 id → 定义。 */
    public static GeoResource resource(String id) {
        return GeoResourcesLoader.get(id);
    }

    /** 探测器方块的位置描述。 */
    public static String describeLocation(Block block) {
        Location l = block.getLocation();
        return "§7(" + l.getBlockX() + ", " + l.getBlockY() + ", " + l.getBlockZ() + ")";
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private static SlimefunItem safeCheck(Block block) {
        try {
            return BlockStorage.check(block);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ItemStack named(Material material, String name, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(legacy(name));
            if (!lore.isEmpty()) {
                List<String> colored = new ArrayList<>(lore.size());
                for (String line : lore) colored.add(legacy(line));
                meta.setLore(colored);
            }
            stack.setItemMeta(meta);
        }
        return stack;
    }

    /** 把 {@code &} / {@code §} 文本转成原版颜色串。 */
    private static String legacy(String s) {
        return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s);
    }

    private static long readLong(Block block, String key, long def) {
        String raw = readString(block, key, null);
        if (raw == null) return def;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static void writeLong(Block block, String key, long value) {
        writeString(block, key, String.valueOf(value));
    }

    private static String readString(Block block, String key, String def) {
        try {
            String raw = BlockStorage.getLocationInfo(block.getLocation(), key);
            return raw == null ? def : raw;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static void writeString(Block block, String key, String value) {
        try {
            BlockStorage.addBlockInfo(block, key, value);
        } catch (Throwable ignored) {
            // 写不进去下次重试
        }
    }
}
