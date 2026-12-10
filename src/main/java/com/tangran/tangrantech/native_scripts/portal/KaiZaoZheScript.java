package com.tangran.tangrantech.native_scripts.portal;

import com.tangran.tangrantech.TT;
import com.tangran.tangrantech.items.ScriptMachineItem;
import com.tangran.tangrantech.machines.geo.GeoChunkTable;
import com.tangran.tangrantech.machines.geo.GeoDeposits;
import com.tangran.tangrantech.machines.geo.GeoResource;
import com.tangran.tangrantech.machines.geo.ProbeIndex;
import com.tangran.tangrantech.native_scripts.NativeLifecycleScript;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import java.util.ArrayList;
import java.util.List;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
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
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * 「传送门/开凿者」的原生实现（{@code super_mb_machine.yml} 里的 {@code TR_KZZ}）。
 *
 * <h2>完整流程（按需求分阶段实现）</h2>
 * <ol>
 *   <li><b>阶段一</b>（已实现）：右键本体任意方块 → 列出附近<b>属于自己</b>的地形探测器，
 *       每个图标用探测器本体物品，lore 写它的坐标与所在区块；</li>
 *   <li><b>阶段二</b>：点某个探测器 → 选中它所在区块，界面列出该区块的矿脉与储量；</li>
 *   <li><b>阶段三</b>：点某种矿 → 选中开采目标 → 点「开采」关闭界面；</li>
 *   <li><b>阶段四</b>：右键应力结构开始采集，每次产出 1 个，区块储量减 1，到 0 为止；
 *       产物进入收集结构。</li>
 * </ol>
 *
 * <p>阶段二之后的界面状态需要跨越「关掉界面 → 右键另一台结构」传递，所以选中态
 * 存在<b>玩家身上</b>（UUID → 选择结果），而不是界面上。</p>
 */
public final class KaiZaoZheScript implements NativeLifecycleScript {

    /** 开凿者方块 id。 */
    private static final String ITEM_ID = "TR_KZZ";

    /** 地形探测器方块 id。 */
    private static final String PROBE_ID = "TR_DXTCQ";

    /** 搜索探测器的水平半径（格）。 */
    private static final int SEARCH_RADIUS = 16;

    /** 搜索探测器的垂直半径（格）。 */
    private static final int SEARCH_Y = 4;

    private static final int MENU_SIZE = 54;
    private static final int CLOSE_SLOT = 49;

    private static final String PREFIX = "§8[§8开凿者§8] ";

    private static final ItemStack FILLER = named(Material.GRAY_STAINED_GLASS_PANE, "§8", List.of());
    private static final ItemStack CLOSE = named(Material.BARRIER, "§c§l关闭", List.of());

    public KaiZaoZheScript() {}

    @Override
    public Iterable<Listener> listeners() {
        return List.of(new KaiZaoMenuListener(), new LeverListener());
    }

    /** 右键拉杆 = 拉扯力（应力系统入口）。 */
    private static final class LeverListener implements Listener {
        @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
        public void onInteract(PlayerInteractEvent event) {
            if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
            Block clicked = event.getClickedBlock();
            if (clicked == null || clicked.getType() != Material.LEVER) return;
            try {
                StressSystem.onLever(event.getPlayer(), clicked);
            } catch (Throwable t) {
                TT.log("[开凿者] 拉杆处理异常: " + t);
            }
        }
    }

    // ==================================================================
    // 入口
    // ==================================================================

    @Override
    public Object invoke(String fn, Object... args) {
        if ("onUse".equals(fn)) {
            if (args.length == 0 || !(args[0] instanceof PlayerInteractEvent event)) return Boolean.FALSE;
            try {
                return handleUse(event) ? Boolean.TRUE : Boolean.FALSE;
            } catch (Throwable t) {
                TT.log("[开凿者] 右键处理异常: " + t);
                return Boolean.FALSE;
            }
        }
        if ("tick".equals(fn)) {
            // 脚本型不自动 tick 做事（开采由右键应力结构触发）
            return null;
        }
        return null;
    }

    // ==================================================================
    // 右键本体 → 探测器列表
    // ==================================================================

    private static boolean handleUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return false;
        Block block = event.getClickedBlock();
        if (block == null) return false;

        SlimefunItem sf = safeCheck(block);
        if (sf == null || !ITEM_ID.equalsIgnoreCase(sf.getId())) return false;

        Player player = event.getPlayer();

        // 只有空手才走「切层 / 开关投影 / 开界面」这一套；
        // 手里拿着东西（方块、漏斗、扳手…）就当成正常交互，别抢玩家的操作
        if (!isHandEmpty(player)) return false;

        event.setCancelled(true);

        // ── 右键分流 ──
        //  未成形（主体没搭完）：右键 = 切下一层；潜行右键 = 开关整体投影
        //  主体成形、卫星没齐：右键 = 切下一层；潜行右键 = 开关卫星投影
        //  整体成形：右键 = 打开界面；潜行右键 = 无操作
        boolean formed = true;
        boolean satDone = true;
        if (sf instanceof com.tangran.tangrantech.machines.supermb.SuperMbCore coreItem) {
            formed = coreItem.checkStructureOnly(block);
            satDone = coreItem.satellitesFormed(block);
        }

        if (!formed) {
            if (player.isSneaking()) {
                boolean on = com.tangran.tangrantech.machines.superblock.SuperBlocks.toggleProjection(block);
                tell(player, on ? "§a投影已开启" : "§7投影已关闭");
            } else {
                String msg = com.tangran.tangrantech.machines.superblock.SuperBlocks
                        .cycleLayerOf(block, player.isSneaking());
                if (msg != null) tell(player, msg);
            }
            refreshPreviewNow(block, sf);
            return true;          // 未成形一律不打开界面
        }

        if (!satDone) {
            if (player.isSneaking()) {
                boolean on = com.tangran.tangrantech.machines.superblock.SuperBlocks.toggleProjection(block);
                tell(player, on ? "§a投影已开启" : "§7投影已关闭");
            } else {
                String msg = com.tangran.tangrantech.machines.superblock.SuperBlocks
                        .cycleLayerOf(block, player.isSneaking());
                if (msg != null) tell(player, msg);
            }
            refreshPreviewNow(block, sf);
            return true;
        }

        // 整体成形：打开探测器列表
        List<Block> probes = findProbes(block.getLocation(), player);
        Inventory inv = buildProbeList(player, block, probes);

        Bukkit.getScheduler().runTask(TT.plugin(), () -> {
            if (player.isOnline()) player.openInventory(inv);
        });
        return true;
    }

    /**
     * 查询该玩家名下的<b>全部</b>地形探测器（全世界范围）。
     *
     * <h2>为什么查库而不是扫描</h2>
     * <p>早期实现是球形扫描 16 格，一放大到全世界就是每 tick 几十万格，不可行。
     * 现在探测器放置时由 {@code ProbeIndexListener} 写进 {@code probe_index.db}，
     * 这里一次 {@code WHERE owner=?} 查询就能拿到全部（几百台也就毫秒级）。</p>
     *
     * <p>块没加载的探测器仍会列出来（坐标有效即可），只是「通电状态」要等加载后才能读 ——
     * 列表里会显示「未加载」而不是「未通电」。</p>
     */
    private static List<Block> findProbes(Location center, Player player) {
        List<Block> out = new ArrayList<>();
        String uuid = player.getUniqueId().toString();

        List<Location> locs = ProbeIndex.available()
                ? ProbeIndex.listByOwner(uuid)
                : scanNearby(center, uuid);       // 库不可用时退回扫描

        for (Location loc : locs) {
            if (loc.getWorld() == null) continue;
            World w = loc.getWorld();
            // 只取已加载区块，避免 getBlock 触发区块加载卡服
            if (!w.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) continue;
            Block b = loc.getBlock();
            try {
                String id = BlockStorage.checkID(b);
                if (id == null || !PROBE_ID.equalsIgnoreCase(id)) {
                    ProbeIndex.remove(loc);       // 方块已不在，顺手清掉脏记录
                    continue;
                }
            } catch (Throwable ignored) {
                continue;
            }
            out.add(b);
        }

        // 离开凿者近的排前面（跨世界的一律排后面）
        out.sort((a, b2) -> {
            boolean sameA = a.getWorld() != null && a.getWorld().equals(center.getWorld());
            boolean sameB = b2.getWorld() != null && b2.getWorld().equals(center.getWorld());
            if (sameA != sameB) return sameA ? -1 : 1;
            if (!sameA) return 0;
            return Double.compare(a.getLocation().distanceSquared(center),
                    b2.getLocation().distanceSquared(center));
        });
        return out;
    }

    /** 库不可用时的兜底：小范围扫描（能力有限，仅保证功能不崩）。 */
    private static List<Location> scanNearby(Location center, String uuid) {
        List<Location> out = new ArrayList<>();
        World world = center.getWorld();
        if (world == null) return out;
        int cx = center.getBlockX();
        int cy = center.getBlockY();
        int cz = center.getBlockZ();
        int r2 = SEARCH_RADIUS * SEARCH_RADIUS;
        for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
            for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
                if (dx * dx + dz * dz > r2) continue;
                for (int dy = -SEARCH_Y; dy <= SEARCH_Y; dy++) {
                    Block b = world.getBlockAt(cx + dx, cy + dy, cz + dz);
                    String id;
                    try {
                        id = BlockStorage.checkID(b);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    if (id == null || !PROBE_ID.equalsIgnoreCase(id)) continue;
                    String owner = TerrainProbeScript.ownerOf(b);
                    if (owner != null && owner.equalsIgnoreCase(uuid)) out.add(b.getLocation());
                }
            }
        }
        return out;
    }

    /** 构建探测器列表界面。 */
    private static Inventory buildProbeList(Player player, Block kzz, List<Block> probes) {
        KaiZaoMenu holder = new KaiZaoMenu(kzz.getLocation(), Stage.PROBE_LIST);
        Inventory inv = Bukkit.createInventory(holder, MENU_SIZE,
                legacy("§8开凿者 §7· 选择地形探测器"));
        holder.inventory = inv;

        for (int i = 0; i < MENU_SIZE; i++) inv.setItem(i, FILLER);
        inv.setItem(CLOSE_SLOT, CLOSE);

        if (probes.isEmpty()) {
            inv.setItem(22, named(Material.BARRIER, "§c附近没有属于你的地形探测器", List.of(
                    legacy("§7搜索半径：§f" + SEARCH_RADIUS + " 格"),
                    legacy("§7先放置地形探测器并通电，右键它完成归属登记"))));
            return inv;
        }

        int slot = 0;
        for (Block probe : probes) {
            if (slot >= CLOSE_SLOT) break;
            ItemStack icon = probeIcon(probe);
            GeoChunkTable.Table table = TerrainProbeScript.tableOf(probe);
            Location l = probe.getLocation();

            ItemMeta meta = icon.getItemMeta();
            if (meta != null) {
                meta.setDisplayName(legacy("§b地形探测器"));
                List<String> lore = new ArrayList<>();
                lore.add(legacy("§7坐标：§f" + l.getBlockX() + ", " + l.getBlockY() + ", " + l.getBlockZ()));
                lore.add(legacy("§7区块：§f[" + (l.getBlockX() >> 4) + ", " + (l.getBlockZ() >> 4) + "]"));
                boolean powered = TerrainProbeScript.isPowered(probe);
                lore.add(legacy("§7状态：" + (powered ? "§a已通电" : "§c未通电")));
                lore.add(legacy(
                        GeoDeposits.probed(l)
                                ? "§7矿脉：§f" + (table.isEmpty() ? "无" : table.deposits().size() + " 种")
                                : "§7矿脉：§e未探测（右键探测器打开一次）"));
                lore.add("");
                lore.add(powered
                        ? legacy("§e▶ 点击选定这个区块")
                        : legacy("§c✖ 探测器未通电，无法选定（给它接上能量）"));
                meta.setLore(lore);
                icon.setItemMeta(meta);
            }
            inv.setItem(slot++, icon);
        }

        inv.setItem(53, named(Material.PAPER, "§7开凿者", List.of(
                legacy("§7可用探测器：§f" + probes.size()),
                legacy("§8只显示属于你的地形探测器"))));
        return inv;
    }

    /**
     * 取探测器图标。
     *
     * <p>优先用方块自身的物品（保留原来的外观）；<b>取不到时也必须是带名字的图标</b> ——
     * 早期实现直接 {@code new ItemStack(MATERIAL)} 兜底，玩家看到的就是一个没名字的
     * 原版方块，误以为探测器"变成了原版物品"。这里统一兜底成带名字的图标。</p>
     */
    private static ItemStack probeIcon(Block probe) {
        try {
            // 绝对不能用 BlockStorage.retrieve(Block)：它内部会 clearBlockInfo，
            // 一调用就把方块的粘液数据清掉，探测器当场退化成原版方块。
            // 这里只取「物品模板」—— check() 是纯读，安全。
            SlimefunItem sf = BlockStorage.check(probe);
            if (sf != null && sf.getItem() != null) {
                ItemStack copy = sf.getItem().clone();
                copy.setAmount(1);
                return copy;
            }
        } catch (Throwable ignored) {
            // 落到兜底
        }
        return named(Material.CALIBRATED_SCULK_SENSOR, "§b地形探测器", List.of());
    }

    /** 点某个探测器 → 打开它所在区块的资源列表。 */
    private static void handleProbeClick(Player player, KaiZaoMenu menu, int slot, Inventory clicked) {
        if (clicked == null) return;
        ItemStack item = clicked.getItem(slot);
        if (item == null || item.getType().isAir()) return;
        if (!item.hasItemMeta() || item.getItemMeta() == null) return;
        List<String> lore = item.getItemMeta().getLore();
        if (lore == null || lore.isEmpty()) return;

        // lore 第一行是「§7坐标：§f x, y, z」
        String coordLine = ChatColor.stripColor(lore.get(0));
        String coords = coordLine.replaceAll(".*?：", "").trim();
        String[] parts = coords.split("\\s*,\\s*");
        if (parts.length != 3) return;
        try {
            int x = Integer.parseInt(parts[0]);
            int y = Integer.parseInt(parts[1]);
            int z = Integer.parseInt(parts[2]);
            World world = menu.kzzLoc.getWorld();
            if (world == null) return;
            Location probeLoc = new Location(world, x, y, z);

            // 未通电的探测器不能选定：否则开凿者会拿一个停摆的探测器去开采
            Block probeBlock = world.getBlockAt(x, y, z);
            if (!TerrainProbeScript.isPowered(probeBlock)) {
                tell(player, "§c这台地形探测器未通电，无法选定。§7请先给它接上能量。");
                return;
            }

            player.openInventory(buildResourceList(player, menu.kzzLoc, probeLoc));
        } catch (NumberFormatException ignored) {
            // 坐标解析失败就不响应
        }
    }

    /** 点某个资源 → 选中它（写进核心方块），关界面提示去拉杆。 */
    private static void handleResourceClick(Player player, KaiZaoMenu menu, int slot, Inventory clicked) {
        if (clicked == null) return;
        ItemStack item = clicked.getItem(slot);
        if (item == null || item.getType().isAir()) return;
        if (item.getType() == Material.PAPER || item.getType() == Material.BARRIER) return;

        ItemMeta meta = item.getItemMeta();
        if (meta == null || meta.getLore() == null) return;
        String id = null;
        for (String line : meta.getLore()) {
            String plain = ChatColor.stripColor(line);
            if (plain.startsWith("资源 id：")) {
                id = plain.substring("资源 id：".length()).trim();
                break;
            }
        }
        if (id == null) return;

        Block core = menu.kzzLoc.getBlock();
        StressSystem.select(core, menu.probeLoc, id);
        player.closeInventory();
        tell(player, "§a已选定资源：§f" + id + "§a，现在去疯狂拉杆吧"
                + "（§e" + StressSystem.REQUIRED + " 糖力§a 采一个）");
    }

    /** 构建某区块的资源列表界面。 */
    private static Inventory buildResourceList(Player player, Location kzzLoc, Location probeLoc) {
        GeoChunkTable.Table table = TerrainProbeScript.tableOf(probeLoc.getBlock());
        int cx = probeLoc.getBlockX() >> 4;
        int cz = probeLoc.getBlockZ() >> 4;

        KaiZaoMenu holder = new KaiZaoMenu(kzzLoc, Stage.CHUNK_RESOURCES);
        holder.probeLoc = probeLoc;
        holder.chunkX = cx;
        holder.chunkZ = cz;
        Inventory inv = Bukkit.createInventory(holder, MENU_SIZE,
                legacy("§8开凿者 §7· 区块 [" + cx + ", " + cz + "]"));
        holder.inventory = inv;

        for (int i = 0; i < MENU_SIZE; i++) inv.setItem(i, FILLER);
        inv.setItem(CLOSE_SLOT, CLOSE);

        if (table.isEmpty()) {
            boolean probed = GeoDeposits.probed(probeLoc);
            inv.setItem(22, named(Material.BARRIER,
                    probed ? "§c这个区块没有矿脉" : "§c这个区块还没探测过",
                    probed
                            ? List.of(legacy("§7换个探测器再试"))
                            : List.of(legacy("§7右键地形探测器打开一次，完成探测后再来开采"))));
            return inv;
        }

        int slot = 0;
        for (GeoChunkTable.Deposit d : table.deposits()) {
            if (slot >= CLOSE_SLOT) break;
            ItemStack icon = d.resource().display();
            if (icon == null) icon = named(Material.STONE, d.resource().name(), List.of());
            icon = icon.clone();
            icon.setAmount(1);

            int mined = com.tangran.tangrantech.machines.geo.ProbeIndex
                    .minedOf(probeLoc.getWorld().getName(), cx, cz, d.resource().id());
            int remain = Math.max(0, d.amount() - mined);

            ItemMeta meta = icon.getItemMeta();
            if (meta != null) {
                meta.setDisplayName(legacy(d.resource().name()));
                List<String> lore = new ArrayList<>();
                lore.add(legacy("§7剩余储量：§e" + remain + " §8/ §7总计 §f" + d.amount()));
                lore.add(legacy("§7已采走：§f" + mined));
                lore.add(legacy("§7单次开采：§f1 §7个"));
                lore.add(legacy("§8资源 id：" + d.resource().id()));
                lore.add("");
                lore.add(legacy(remain <= 0 ? "§c已采完，换一种资源" : "§e▶ 点击选定开采这种资源"));
                meta.setLore(lore);
                icon.setItemMeta(meta);
            }
            inv.setItem(slot++, icon);
        }
        inv.setItem(53, named(Material.REDSTONE, "§7提示", List.of(
                legacy("§7选好后关闭界面"),
                legacy("§7去右键应力装置的拉杆"))));
        return inv;
    }

    // ==================================================================
    // 界面状态
    // ==================================================================

    /** 界面阶段（后续阶段二/三会用到）。 */
    public enum Stage {
        PROBE_LIST,
        CHUNK_RESOURCES,
        CONFIRM
    }

    /** 开凿者界面的 holder，记住当前阶段与选中的区块。 */
    public static final class KaiZaoMenu implements InventoryHolder {
        public final Location kzzLoc;
        public final Stage stage;
        /** 选中的探测器位置（阶段二之后有值）。 */
        public Location probeLoc;
        public int chunkX;
        public int chunkZ;
        Inventory inventory;

        KaiZaoMenu(Location kzzLoc, Stage stage) {
            this.kzzLoc = kzzLoc;
            this.stage = stage;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    /** 只读：点什么都不让拿走，点关闭就关。 */
    private static final class KaiZaoMenuListener implements Listener {

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        public void onClick(InventoryClickEvent event) {
            if (!(event.getView().getTopInventory().getHolder() instanceof KaiZaoMenu menu)) return;
            if (event.getRawSlot() < MENU_SIZE) {
                event.setCancelled(true);
                if (event.getRawSlot() == CLOSE_SLOT && event.getWhoClicked() instanceof Player p) {
                    p.closeInventory();
                    return;
                }
                if (!(event.getWhoClicked() instanceof Player player)) return;
                if (menu.stage == Stage.PROBE_LIST) {
                    handleProbeClick(player, menu, event.getRawSlot(), event.getClickedInventory());
                } else if (menu.stage == Stage.CHUNK_RESOURCES) {
                    handleResourceClick(player, menu, event.getRawSlot(), event.getClickedInventory());
                }
            } else if (event.isShiftClick()) {
                event.setCancelled(true);
            }
        }

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        public void onDrag(InventoryDragEvent event) {
            if (!(event.getView().getTopInventory().getHolder() instanceof KaiZaoMenu)) return;
            for (int raw : event.getRawSlots()) {
                if (raw < MENU_SIZE) {
                    event.setCancelled(true);
                    return;
                }
            }
        }
    }

    // ==================================================================
    // 工具
    // ==================================================================

    /**
     * 切层 / 开关投影后立即刷新一次投影，不等 tick 节流。
     * 玩家点了按钮就该马上看到变化。
     */
    private static void refreshPreviewNow(Block block, SlimefunItem sf) {
        try {
            if (sf instanceof com.tangran.tangrantech.machines.supermb.SuperMbCore core) {
                core.refreshPreview(block);
            } else if (sf instanceof com.tangran.tangrantech.machines.supermb.SuperMbSatellite sat) {
                sat.refreshPreview(block);
            }
        } catch (Throwable ignored) {
            // 刷新失败不影响状态已生效，下次 tick 会补上
        }
    }

    /** 主手是否空着。 */
    private static boolean isHandEmpty(Player player) {
        try {
            var hand = player.getInventory().getItemInMainHand();
            return hand == null || hand.getType().isAir();
        } catch (Throwable ignored) {
            return true;
        }
    }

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

    private static String legacy(String s) {
        return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s);
    }

    /** 聊天提示（阶段四开采时会用到）。 */
    static void tell(Player player, String msg) {
        player.sendMessage(PREFIX + legacy(msg));
    }
}
