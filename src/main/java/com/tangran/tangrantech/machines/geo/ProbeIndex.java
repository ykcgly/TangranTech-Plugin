package com.tangran.tangrantech.machines.geo;

import com.tangran.tangrantech.TT;
import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * 地形探测器索引（全世界范围，SQLite 持久化）。
 *
 * <h2>为什么不用扫描</h2>
 * <p>开凿者要列出「玩家放过的全部地形探测器」。半径扫描的做法在 16 格内还行，
 * 一旦放大到全世界就是每 tick 几十万格 —— 完全不可行。
 * Slimefun 本体的 GPS 发射器也是走数据库的，这里同理。</p>
 *
 * <h2>表结构</h2>
 * <pre>
 * probes(owner, world, x, y, z, chunk_x, chunk_z, placed_at)
 * PRIMARY KEY(owner, world, x, y, z)     ← 天然去重，重复放置自动覆盖
 * INDEX idx_owner(owner)                 ← 按玩家查是唯一热点
 * </pre>
 *
 * <p>{@code owner} 是玩家的 UUID 字符串。查询走 {@code WHERE owner = ?}，
 * 一个玩家几百台探测器也是毫秒级。</p>
 *
 * <h2>什么时候写</h2>
 * <ul>
 *   <li>放置地形探测器 → {@code BlockPlaceEvent} 插入；</li>
 *   <li>破坏 → {@code BlockBreakEvent} 删除；</li>
 *   <li>右键探测（老方块，没进过索引）→ 补录一次 upsert。</li>
 * </ul>
 *
 * <h2>并发</h2>
 * <p>SQLite 单连接 + 方法级 {@code synchronized}。写入频率极低（只有放置/破坏/首次探测），
 * 不会成为瓶颈；用单连接反而避免了 SQLite 的多写冲突。</p>
 */
public final class ProbeIndex {

    /** 独立库文件（不动玩家数据那个 Store 库，互不影响）。 */
    private static final String DB_NAME = "probe_index.db";

    private static Connection conn;

    private ProbeIndex() {}

    /** 插件启用时调用。打不开库就降级为「索引不可用」（开凿者退回扫描模式）。 */
    public static synchronized void init() {
        try {
            File file = new File(TT.plugin.getDataFolder(), DB_NAME);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();

            conn = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
                st.execute("CREATE TABLE IF NOT EXISTS probes ("
                        + "owner TEXT NOT NULL,"
                        + "world TEXT NOT NULL,"
                        + "x INTEGER NOT NULL,"
                        + "y INTEGER NOT NULL,"
                        + "z INTEGER NOT NULL,"
                        + "chunk_x INTEGER NOT NULL,"
                        + "chunk_z INTEGER NOT NULL,"
                        + "placed_at INTEGER NOT NULL,"
                        + "PRIMARY KEY (owner, world, x, y, z))");
                st.execute("CREATE INDEX IF NOT EXISTS idx_probes_owner ON probes(owner)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_probes_chunk ON probes(world, chunk_x, chunk_z)");
                // 已采量：按「世界 + 区块 + 资源」记账。
                // 记在区块上而不是开凿者方块上 —— 同一区块被多台开凿者采、
                // 探测器被拆了重建，剩余量都必须一致。
                st.execute("CREATE TABLE IF NOT EXISTS mined ("
                        + "world TEXT NOT NULL,"
                        + "chunk_x INTEGER NOT NULL,"
                        + "chunk_z INTEGER NOT NULL,"
                        + "resource TEXT NOT NULL,"
                        + "amount INTEGER NOT NULL,"
                        + "PRIMARY KEY (world, chunk_x, chunk_z, resource))");
                // 区块原始储量：地形探测器首次打开时随机生成并落库，
                // 之后探测 / 开采全部读这份（旧实现是按种子确定性现算，不入库）。
                // deposit_chunks 是「这个区块已经生成过」的标记——矿脉可能天然为空，
                // 光看 deposits 有没有行区分不了「没探测」和「探测了但没有」。
                st.execute("CREATE TABLE IF NOT EXISTS deposit_chunks ("
                        + "world TEXT NOT NULL,"
                        + "chunk_x INTEGER NOT NULL,"
                        + "chunk_z INTEGER NOT NULL,"
                        + "generated_at INTEGER NOT NULL,"
                        + "PRIMARY KEY (world, chunk_x, chunk_z))");
                st.execute("CREATE TABLE IF NOT EXISTS deposits ("
                        + "world TEXT NOT NULL,"
                        + "chunk_x INTEGER NOT NULL,"
                        + "chunk_z INTEGER NOT NULL,"
                        + "resource TEXT NOT NULL,"
                        + "amount INTEGER NOT NULL,"
                        + "PRIMARY KEY (world, chunk_x, chunk_z, resource))");
            }
            TT.plugin.getLogger().info("probe_index.db: 地形探测器索引已就绪");
        } catch (Throwable t) {
            conn = null;
            TT.log("probe_index.db 打开失败，开凿者将退回范围扫描模式: " + t);
        }
    }

    public static synchronized void shutdown() {
        if (conn == null) return;
        try {
            // WAL 模式下已采量可能还在 -wal 文件里；显式 checkpoint 再关连接，
            // 否则服务器重启会把最近的开采记录丢掉（表现为「剩余量被刷新」）
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            } catch (SQLException ignored) {
                // checkpoint 失败也要继续关连接
            }
            conn.close();
        } catch (SQLException ignored) {
            // 关不掉也无所谓，进程退出会释放
        }
        conn = null;
    }

    public static synchronized boolean available() {
        return conn != null;
    }

    // ==================================================================
    // 写入
    // ==================================================================

    /** 记录（或覆盖）一台探测器的归属。 */
    public static synchronized void record(String ownerUuid, Location loc) {
        if (conn == null || ownerUuid == null || loc == null || loc.getWorld() == null) return;
        String sql = "INSERT INTO probes(owner,world,x,y,z,chunk_x,chunk_z,placed_at) "
                + "VALUES(?,?,?,?,?,?,?,?) "
                + "ON CONFLICT(owner,world,x,y,z) DO UPDATE SET placed_at=excluded.placed_at";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ownerUuid);
            ps.setString(2, loc.getWorld().getName());
            ps.setInt(3, loc.getBlockX());
            ps.setInt(4, loc.getBlockY());
            ps.setInt(5, loc.getBlockZ());
            ps.setInt(6, loc.getBlockX() >> 4);
            ps.setInt(7, loc.getBlockZ() >> 4);
            ps.setLong(8, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            TT.log("probe_index 记录失败 " + loc + ": " + e.getMessage());
        }
    }

    /** 删除某台探测器的全部归属记录（破坏时调用）。 */
    public static synchronized void remove(Location loc) {
        if (conn == null || loc == null || loc.getWorld() == null) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM probes WHERE world=? AND x=? AND y=? AND z=?")) {
            ps.setString(1, loc.getWorld().getName());
            ps.setInt(2, loc.getBlockX());
            ps.setInt(3, loc.getBlockY());
            ps.setInt(4, loc.getBlockZ());
            ps.executeUpdate();
        } catch (SQLException e) {
            TT.log("probe_index 删除失败 " + loc + ": " + e.getMessage());
        }
    }

    /** 清理某个世界上已经不存在的记录（世界被删/方块被其它方式移除）。 */
    public static synchronized int purgeMissing() {
        if (conn == null) return 0;
        int removed = 0;
        List<Location> all = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT world,x,y,z FROM probes");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                World w = Bukkit.getWorld(rs.getString(1));
                if (w == null) {
                    removed++;   // 世界都没了，直接算作要删
                    continue;
                }
                all.add(new Location(w, rs.getInt(2), rs.getInt(3), rs.getInt(4)));
            }
        } catch (SQLException e) {
            TT.log("probe_index 读取失败: " + e.getMessage());
            return 0;
        }
        for (Location loc : all) {
            try {
                String id = me.mrCookieSlime.Slimefun.api.BlockStorage.checkID(loc.getBlock());
                if (id == null) {
                    remove(loc);
                    removed++;
                }
            } catch (Throwable ignored) {
                // 区块没加载，跳过
            }
        }
        return removed;
    }

    // ==================================================================
    // 查询
    // ==================================================================

    /** 某个玩家名下的全部探测器（世界已卸载的记录会被跳过）。 */
    public static synchronized List<Location> listByOwner(String ownerUuid) {
        List<Location> out = new ArrayList<>();
        if (conn == null || ownerUuid == null) return out;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT world,x,y,z FROM probes WHERE owner=? ORDER BY placed_at DESC")) {
            ps.setString(1, ownerUuid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    World w = Bukkit.getWorld(rs.getString(1));
                    if (w == null) continue;
                    out.add(new Location(w, rs.getInt(2), rs.getInt(3), rs.getInt(4)));
                }
            }
        } catch (SQLException e) {
            TT.log("probe_index 查询失败: " + e.getMessage());
        }
        return out;
    }

    /** 某个玩家名下的探测器数量（界面显示用，不拉坐标）。 */
    public static synchronized int countByOwner(String ownerUuid) {
        if (conn == null || ownerUuid == null) return 0;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM probes WHERE owner=?")) {
            ps.setString(1, ownerUuid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            return 0;
        }
    }

    /** 全局探测器总数（诊断用）。 */
    public static synchronized int total() {
        if (conn == null) return 0;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM probes")) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            return 0;
        }
    }

    // ==================================================================
    // 已采量（区块级共享）
    // ==================================================================

    /** 某区块某种资源已经被采走多少。 */
    public static synchronized int minedOf(String world, int chunkX, int chunkZ, String resourceId) {
        if (conn == null || world == null || resourceId == null) return 0;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT amount FROM mined WHERE world=? AND chunk_x=? AND chunk_z=? AND resource=?")) {
            ps.setString(1, world);
            ps.setInt(2, chunkX);
            ps.setInt(3, chunkZ);
            ps.setString(4, resourceId.toUpperCase(Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            return 0;
        }
    }

    /** 记一笔开采（累加）。 */
    public static synchronized void addMined(String world, int chunkX, int chunkZ,
                                             String resourceId, int delta) {
        if (conn == null || world == null || resourceId == null || delta <= 0) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO mined(world,chunk_x,chunk_z,resource,amount) VALUES(?,?,?,?,?) "
                        + "ON CONFLICT(world,chunk_x,chunk_z,resource) "
                        + "DO UPDATE SET amount = amount + excluded.amount")) {
            ps.setString(1, world);
            ps.setInt(2, chunkX);
            ps.setInt(3, chunkZ);
            ps.setString(4, resourceId.toUpperCase(Locale.ROOT));
            ps.setInt(5, delta);
            ps.executeUpdate();
        } catch (SQLException e) {
            TT.log("probe_index 已采量写入失败: " + e.getMessage());
        }
    }

    /** 某个区块里是否已有该玩家的探测器（避免同区块重复标记）。 */
    public static synchronized boolean hasInChunk(String ownerUuid, World world, int chunkX, int chunkZ) {
        if (conn == null || ownerUuid == null || world == null) return false;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM probes WHERE owner=? AND world=? AND chunk_x=? AND chunk_z=? LIMIT 1")) {
            ps.setString(1, ownerUuid);
            ps.setString(2, world.getName());
            ps.setInt(3, chunkX);
            ps.setInt(4, chunkZ);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            return false;
        }
    }

    // ==================================================================
    // 区块原始储量（首次探测时生成并落库）
    // ==================================================================

    /** 该区块是否已经生成过储量（矿脉为空的区块同样会有标记）。 */
    public static synchronized boolean hasChunkDeposits(String world, int chunkX, int chunkZ) {
        if (conn == null || world == null) return false;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM deposit_chunks WHERE world=? AND chunk_x=? AND chunk_z=? LIMIT 1")) {
            ps.setString(1, world);
            ps.setInt(2, chunkX);
            ps.setInt(3, chunkZ);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            return false;
        }
    }

    /** 读取某区块的原始储量（资源 id → 数量，储量降序）。区块没生成过返回空表。 */
    public static synchronized java.util.LinkedHashMap<String, Integer> loadDeposits(
            String world, int chunkX, int chunkZ) {
        java.util.LinkedHashMap<String, Integer> out = new java.util.LinkedHashMap<>();
        if (conn == null || world == null) return out;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT resource, amount FROM deposits "
                + "WHERE world=? AND chunk_x=? AND chunk_z=? ORDER BY amount DESC")) {
            ps.setString(1, world);
            ps.setInt(2, chunkX);
            ps.setInt(3, chunkZ);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.put(rs.getString(1), rs.getInt(2));
            }
        } catch (SQLException e) {
            TT.log("probe_index 储量读取失败: " + e.getMessage());
        }
        return out;
    }

    /**
     * 写入某区块的原始储量 + 「已生成」标记。
     *
     * <p>行用 {@code INSERT OR REPLACE}：万一两条路径同时生成（理论不会——生成只在
     * 主线程右键事件里做），后写覆盖先写，不会出现一半一半。</p>
     */
    public static synchronized void storeDeposits(String world, int chunkX, int chunkZ,
                                                  Map<String, Integer> amounts) {
        if (conn == null || world == null || amounts == null) return;
        try {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO deposits(world,chunk_x,chunk_z,resource,amount) "
                    + "VALUES(?,?,?,?,?)")) {
                for (Map.Entry<String, Integer> en : amounts.entrySet()) {
                    ps.setString(1, world);
                    ps.setInt(2, chunkX);
                    ps.setInt(3, chunkZ);
                    ps.setString(4, en.getKey().toUpperCase(Locale.ROOT));
                    ps.setInt(5, en.getValue());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO deposit_chunks(world,chunk_x,chunk_z,generated_at) "
                    + "VALUES(?,?,?,?)")) {
                ps.setString(1, world);
                ps.setInt(2, chunkX);
                ps.setInt(3, chunkZ);
                ps.setLong(4, System.currentTimeMillis());
                ps.executeUpdate();
            }
            conn.commit();
        } catch (SQLException e) {
            try {
                conn.rollback();
            } catch (SQLException ignored) {
                // 回滚失败只能靠下次重生成覆盖
            }
            TT.log("probe_index 储量写入失败 " + world + " [" + chunkX + ", " + chunkZ + "]: " + e.getMessage());
        } finally {
            try {
                conn.setAutoCommit(true);
            } catch (SQLException ignored) {
                // 连接已坏，下次 init 重建
            }
        }
    }
}
