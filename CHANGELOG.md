# 更新日志

> **玩家视角**的更新日志在游戏内「日志」分类里（`content/items.yml` 的 `Tr_rz*` 物品，目前到 `Tr_rz23`）。
> 本文件只记**开发者视角**的改动：改了什么文件、为什么改、有什么迁移注意。
> 2.1.7 之前的详细技术记录见根目录 `转化报告.md`（1288 行）。

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，日期为 `年-月-日`。

---

## 2.3.1 — 2026-12-12

**主题：投影朝向手动切换 + 两条管理员指令 + 控制台降噪。**

### 投影朝向：Shift+右键 5 态循环

核心方块上 **Shift+右键**循环切换投影，顺序：

```
自动/关闭 ──▶ 北 ──▶ 东 ──▶ 南 ──▶ 西 ──▶ 关闭 ──▶ 北 ──▶ …
```

也就是「前四次切换方向，第五次关闭投影」，如此往复。

- 状态存核心方块数据 `TTManualDir`：缺失 = 自动（跟随方块 facing）；
  `"0"`~`"3"` = 强制 北/东/南/西；`"off"` = 投影关闭（结构与判定照常，只是不生成投影实体）。
- `SuperStructure.dirOfUncached` 最前面读它，**优先级高于方块 facing** ——
  否则玩家一转投影方向，facing 又把方向拽回去。
- 换方向要 **destroy + 重建 Inst**：`Inst.dir` 是 `final`，`correct` 缓存、
  `layerYs` 层表、投影实体全是按建档方向算的，不重建会出现
  「投影按新方向画、判定按旧方向算」的错位。
- 分支放在 `ownsRightClick()` 判断**之前** —— 朝向是引擎能力，不该由各机器脚本各写一遍，
  这样开凿者三台（`SuperMbCore` / `SuperMbSatellite`）也能直接用。

### 填充棒跟随投影方向

`LargeStructureFillScript` → `SuperMbRegistry.effectiveDir` → `SuperStructure.dirOf`
链路本来就走 `dirOf`，所以 `TTManualDir` 一改，填充棒自动按新方向补格，
`super_multi_block_machines` 的 `scanCells` 同样跟随。**无需额外改动。**

### 新增 `/tr zkhct`：可视化删除终刻合成台配方

```
/tr zkhct    →  打开 54 格箱子，列出磁盘上的全部配方
```

- 每格显示成品本体（带 `nbt` 就用 `ItemNbt.fromBase64` 还原真实外观），
  lore 给出成品 id / 材料数 / 文件名。
- **点一下直接删除**：删原文件 → 调 `FinalCraftingTableScript.invalidateRecipeCache()`
  → 玩家侧下次打开界面立刻看不到，不用重载插件、不用等 5 秒 TTL。
  **不做备份**（按需求）。
- 只列磁盘配方；jar 内置的（糖心 / 自动甘霖神龛）删不掉——
  它们在插件包内部，删了下次更新又回来。
- `TrCommand` 因此实现了 `Listener`，主类注册时一并挂上事件。

### 新增 `/tr storage <玩家>`：代开玩家储物空间

以目标玩家的**数据身份**打开储物空间，可正常增删物品，与他自己操作完全等价。

实现上给 `MenuHolder` 加 `ownerName`：

- `null` = 操作打开者自己的（玩家正常入口）；
- 非 null = 操作目标玩家的，所有 `load` / `save` 都走它。

**关键点：六个 `open*` 方法都要把 ownerName 落进新建的 holder。**
只改 `handle*Click` 不够——`openCategory` / `openFudi` / `openLingpu` /
`openFruitStorage` / `openDongtian` 各自 `new MenuHolder(...)`，
漏传就会变成「界面显示的是对方的物品、实际改的是自己的存档」这种错位。
返回主菜单 / 洞天福地时也要带上，否则点「返回」跳回自己家。

### 控制台降噪

超多方块每 200 tick 一次的「仍未成形: N/M 格就位」改走新的 `TT.debug`，**默认静默**。

- 一台没搭完的机器就能持续刷控制台（两台未成形交替刷就满了）。
- 排查结构问题时启动参数加 `-Dtangrantech.debug=true` 打开，
  也可运行时调 `TT.setDebug(boolean)`。
- 其余 284 处 `TT.log` 全是异常路径，**不动**。

### `/tr help` 补两条指令说明

`zkhct` / `storage` 归入管理段，用 `canUse()` 门控，
和 `give` / `set` / `import` / `reload` 一样只对有 `tangrantech.admin` 的人显示。

---

## 2.3.0 — 2026-12-10

**主题：投影/GEO/厚土防护三项重构 + spark 热点治理。** 本版含行为语义变化与
GEO 数据迁移（见下），故升 minor 而非 patch；2.2.1 仅指终刻合成台那次改动。

### spark 热点修复：删除血量看门狗 + 太虚枢机/破法弓每 tick 开销

spark 实测（1 人在线，25 分钟）：`watchdogTick` 34580ms（7.4% ≈ 1.13ms/tick，
占中位 MSPT 约 30%）、`AutoTaixuHubScript` 12920ms（2.8%）、`Pofabow.tick`
10770ms（2.3%）为糖然前三热点。

- **删除血量看门狗**（方案 b）：`startWatchdog / watchdogTick / WD_EARTH 追踪集 /
  WD_LAST_HP / WD_ALLOWED / WD_MSG_AT / 选中缓存与 invalidateSelected` 整套移除。
  厚土防护保留两道**纯事件**层：事件层物理压 1 / 魔法免疫（onDamageHighest）+
  死亡闸门（onDeath 取消 setHealth(0) 类击杀并回到 1 HP）。移除代价：非致死性
  无事件掉血（别的插件 setHealth 压血不致死）不再回滚。`onDamageMonitor` 瘦身为
  只记「最近伤害事件时间」（死亡闸门的判定数据源）。
- **自动太虚枢机**：进度条改为「有玩家打开界面才渲染」——本体
  `ChestMenu.addMenuOpeningHandler` 开界面即渲染，tick 里 `hasViewer()` + 
  进度未变则跳过（原来空闲态/输出满态每 tick 全量重建 ItemStack+meta+两段
  文本反序列化）；`locKey` 按菜单实例记忆化（WeakHashMap），不再每 tick 现拼
  坐标字符串；Location 取自 `menu.getLocation()` 内部引用。
- **破法弓**：三个箭记录列表的「新建 keep + clear + addAll」每 tick 重建改为
  原地 `removeIf`，零分配。

### 厚土地心火：事件层吸收三处改进（参考纯事件方案）

`onDamageHighest` 对齐纯事件方案的三处改进：魔法免疫集合加入监守者音爆
（SONIC_BOOM，原来漏了，会全额吃满）；物理压 1 点加 `伤害 > 1.0` 守卫
（原实现会把 0.5 的轻碰抬高到 1——「最多 1 点」而非「恰好 1 点」）；
加 `ignoreCancelled = true`（已取消的事件无需再处理）。物理 / 魔法集合
提为 EnumSet 常量。生物射出的弹射物才算物理的精确判定保留。

### 关于 Mixin 拦截 setHealth：判定不可行，现有双层兜底已覆盖

- Mixin 需要 JVM agent（-javaagent 改启动命令 / 运行时自挂载被 JDK 21 的
  JEP 451 限制）——插件部署方式无法保证启动参数；
- CraftPlayer / ServerPlayer 在服务器启动早期加载完毕，早于插件 enable，
  只能走限制极多的 retransformClasses；
- 织入 NMS 会让 1.21.x / 26.3 双版本的维护面翻倍。

替代：看门狗回滚无事件掉血（同 tick 恢复，含 setHealth(0)）+
PlayerDeathEvent 取消作最后闸门——「撤销效果」与「拦截调用」等价，
零启动参数、零版本风险，且看门狗事件化改造后已近零开销。

### 厚土看门狗：删除每刻全玩家扫描，改为事件驱动的厚土追踪集

`watchdogTick()` 原本每刻遍历全部在线玩家：非厚土玩家白走一遍（选中缓存维护 +
isDead + 2 次并发 Map 写），厚土玩家靠 30 秒 TTL 缓存兜底重读存档。现改为
`WD_EARTH` 追踪集——选择状态变化的唯一入口 `setSelected`（玩家自选 / 挑战清空）
与上线 / 下线事件维护集合，看门狗只遍历集合内玩家（通常为空，零工作）。

- 删除 `WD_SELECTED / WD_SELECTED_AT / NONE_SELECTED 哨兵 / 30 秒 TTL` 整套缓存；
- `setSelected → invalidateSelected` 变为追踪集同步点；启动 / reload 给在线玩家
  补一次同步，join 按存档重新收录，quit 清理内存态（基准 / 额度 / 提示节流表）；
- 二阶段挑战封印仍为动态判定（每刻查锁，挑战期间不护不回滚但维护血量基准）；
- 护血回滚行为与提示完全不变，`onDamageMonitor` 的
  「`WD_LAST_HP` 只含厚土玩家」不变量保持成立。

### 地形探测器：未通电右键只提示，不再打开机器界面

Slimefun 的 `SlimefunItemInteractListener` 是裸 `@EventHandler`（NORMAL、不看
PlayerInteractEvent 的取消标记）且先注册先执行——脚本里 `setCancelled(true)`
拦不住它，未通电右键时机器界面先开出来、提示后弹。现改在 Slimefun openMenu
之前分发的可取消事件 `PlayerRightClickEvent` 上拦截：探测器未通电时 cancel
（item/block 双 DENY，菜单开启的 rightClickBlock 整个跳过），玩家只看到
「未通电」提示；通电流程不变。

### GEO 资源改为自有数据库账本（不再挂粘液 GEO 体系）

背景：附属的地理资源此前在粘液本体的 GEO 体系里反复纠缠（探测结果出现在本体
GPS 界面又要想办法隐藏），干净的做法是资源数量完全走自己的数据。

新流程：**玩家右键打开地形探测器时，给所在区块随机生成一份储量并写入
`probe_index.db`**（新表 `deposit_chunks` / `deposits`，生成规则沿用
geo_resources.yml 的供给基数 ± 偏差），之后探测界面与开凿者的开采**只读这份库**——
探测 = 建账，开采 = 销账（已有的 `mined` 已采量表不变）。

- 新增 `GeoDeposits` 门面：`ensure`（首次打开生成入库）/ `read`（只读）/
  `probed`（是否已探测）；
- 探测器界面、开凿者的探测器列表与资源列表、应力系统的开采扣减全部改读库；
- 开凿者界面区分「未探测（右键探测器打开一次）」与「探测了但天然无矿」；
- `probe_index.db` 打不开时退回旧的确定性种子算法（升级前行为），功能不中断；
- **迁移注意**：升级后已存在的区块在首次打开探测器时才建账；此前已开采的
  `mined` 记账保留，若新生成的储量小于已采量，剩余量按 0 显示（采完）。

### 修复：开凿者右键被投影引擎接管（切不了投影层）

**现象**：放下主体发射器后，空手右键只弹容器界面，切层 / 开关投影全部失效，
三台 core（主体 + 应力 + 收集）表现一致。

**根因**：{@code SuperBlocks.onInteract} 在 `EventPriority.LOW` 上接管了
`MONITOR` / `CORE` 里所有位置——包括开凿者的三台 core——并在末尾
`setCancelled(true)` 后自己开菜单。事件一 cancel，Slimefun 的
`BlockUseHandler` 就不再派发，脚本层 `KaiZaoZheScript.onUse` 里那套
「未成形切层 / 潜行开关投影 / 成形开探测器列表」永远收不到调用。

而 `StructureHandle.flags()` 的注释本意是「开凿者不拦截右键」，
但 `SuperFlags` 那几个 boolean 没有一个是「完全别碰事件」，
所以意图落不了地——这是 2.2.0 投影合并（删 SmbPreview、supermb 并入
SuperBlocks 引擎）时留下的右键归属空白。

**修复**：给 `StructureHandle` 加显式开关，不靠 flags 组合猜：

- 新增 `default boolean ownsRightClick() { return false; }`；
- `SuperMbCore` / `SuperMbSatellite` 覆写为 `true`；
- `onInteract` 拿到 `inst` 后立刻 `if (inst.handle.ownsRightClick()) return;` ——
  **不接管也不 cancel**，事件原样留给 Slimefun 的 BlockUseHandler。

`default` 方法保证其余机器（老 4 台超多方块等）一行不用改，行为完全不变。
投影 / 结构判定 / 周期自愈不受影响，`onMachineTick`、`fullRescan`、`DIRTY` 照跑。

### 投影统一：删除红色缺块提示（TTStructureMissingHint）

右键未成形核心时，旧的「缺块提示」会在**每个缺失格**生成一套红色发光物品 +
名称牌，与投影引擎的白光方块 + 黄字指引**同格并存**——玩家看到的就是
「一格两套投影」。该提示本是投影系统不完善年代的补丁，如今投影本身已能
标缺失（白光）、标放错（红光）并给名称，提示成为冗余。

- 删除 `TTStructureMissingHint`（411 行）及 `SuperBlocks` 里全部 5 处调用；
  全部机器（老 4 台 + 开凿者）统一只用 SuperBlocks 投影展示。
- 顺带修投影收养的锚点盲区：文字牌生成在格子上方 +1.35 格，原收养扫描
  半径 0.1 够不到它 → `/reload` 后每格会叠出第二个文字牌。现按
  「角点（方块）/ 文字（+1.35）/ 中心（旧提示红标）」三个互不相交锚点区
  精确收养与清扫，相邻格实体不受影响（下方格文字牌落在 +0.35，不在区内）；
  旧版缺块提示的残留实体也会被自动清掉。

---

## 2.2.1 — 2026-12-10

**主题：终刻合成台支持保存物品的全部组件（附魔 / lore / PDC / 耐久 / 自定义数据）。**

### 背景：一条正在丢数据的路径

改造前，终刻合成台对物品只记录 `kind + id + name`，还原时用模板物品或
`new ItemStack(material)` 现造。这条路径丢三处数据：

1. **玩家存档**：把一把「锋利 V 的钻石剑」放进材料区，关界面再打开会变成白板剑
   （附魔、lore、PDC、耐久全没了）——**这是 bug，不是设计取舍**；
2. **配方成品**：管理员在编译器里摆的附魔物品，保存后只剩 id，玩家合出来是白板；
3. **材料匹配**：只比对 id，于是「附魔钻石冒充白板钻石」和「白板剑冒充锋利 V 的剑」
   两个方向都能钻过去。

### 新增 `util/ItemNbt`

共享的完整组件序列化工具，基于 Paper 1.20.5+ 的
`ItemStack#serializeAsBytes` / `#deserializeBytes`：

| 方法 | 说明 |
|---|---|
| `bytesOf(item)` | 序列化前把数量归一成 1，否则「1 个」和「64 个」字节不同、配方永远匹配失败 |
| `base64Of(item)` | 转 Base64 写进 JSON |
| `fromBase64(str)` | 反序列化，失败返回 `null` 让调用方退化白板 |
| `fingerprint(raw)` | SHA-1 前 12 位，用于日志 |
| `sameBytes(a, b)` | 忽略数量比对完整组件 |
| `hasData(a, blank)` | 判断是否比白板多带了数据 |

与 `StorageSpaceScript` 里那套分桶指纹是同一原理。那份代码已经稳定运行，
本次不回头改它；新代码统一走 `ItemNbt`，避免出现第三份重复实现。

### 数据格式（向后兼容）

新增两个可选字段，老配方与两份内置配方（`TR_TANGXIN` / `TR_ZDGLSK`）
全部是普通粘液物品，**自动走宽松路径，文件一个字都不用改**：

```json
{
  "kind": "mc", "id": "DIAMOND_SWORD", "slot": 0, "amount": 1,
  "strict": true,
  "nbt": "H4sIAAAAAAAA/..."
}
```

| 场景 | 行为 |
|---|---|
| 无 `nbt` | 宽松匹配，与 2.1.9 完全一致 |
| 有 `nbt` 无 `strict` | 只存不验 |
| 有 `nbt` + `strict: true` | 完整字节比对 |
| `nbt` 反序列化失败 | 退化宽松，不卡玩家 |

### 配方缓存

配方可以带 `nbt` 后单条体积可能上百 KB，而 `loadRecipes()` 原本被 `openMain`、
每次翻页、每次 `findRecipeById` 各调一次（每次都全量扫盘 + 读 jar）。
加 5 秒 TTL 合并连续操作；编译器保存后主动 `invalidateRecipeCache()`，
所以**管理员改完是立刻生效**，TTL 只作用于玩家侧的连续点击。

### 其他

- `craft()` 里两段重复的成品检查合并成一次。
- 材料不匹配的报错区分「物品不对」与「组件不对」，后者提示
  「配方要求特定的附魔 / 属性 / 自定义数据」。
- 编译器保存后提示「其中 N 种带自定义数据」，便于判断是否被误判成带数据材料。

---

## 2.2.0 — 2026-12-08

**主题：双线兼容构建 + 新增 `/tr set tasks` 中章任务进度指令。**

### 新增：/tr set &lt;玩家&gt; tasks &lt;任务id|all&gt;

设置中章任务完成进度：

- `all` = 全部 9 个任务设为完成；
- 指定任务 id（如 `sugar_heart`）= 把进度推进到该任务（**含其全部前置**）；
- 复用 `/tr set stage` 同款管线 `completeTaskById`：不查达成条件、不扣上交材料，
  但**按顺序强制完成并发奖励**（存档形状与奖励内容和玩家自己完成时一致，
  `final_hour` 这类特殊任务一并标记）；
- tab 补全：分类 `tasks` + 任务 id / all；幂等（早已完成的部分自动跳过）。

### 双线兼容构建

### 背景

Minecraft 26.1 起弃用 1.x 版本命名（26.3 = 2026-09-15 发布），要求 Java 25；
Paper 坐标格式从 `1.21.x-R0.1-SNAPSHOT` 改为 `26.3.build.N-stable`。
用户口径：**1.21.x 与 26.3 都要可用（双线兼容）**，先发 2.1.10 hotfix，本版为 26.3 支持版。

### 构建产物：一份源码，两个 jar

| 产物 | 服务器 | 依赖基线 | 字节码 |
|---|---|---|---|
| `TangranTech-<v>-standalone.jar` | Paper 1.21.x | paper-api 1.21.11 + Slimefun4-347d926 | Java 21（major 65） |
| `TangranTech-<v>-standalone-mc26.jar` | Paper 26.3+ | paper-api 26.3.build.273-stable + Slimefun-8c866e3 | Java 25（major 69） |

- Gradle wrapper 8.11.1 → **9.1.0**（Java 25 支持的官方起始版本）；
- 新增 `mc26` 源集编译同一份 `src/main/java`（Java 25 工具链 + release 25），
  API 分叉时才在 `src/mc26/java` 放覆写（当前为空）；
- `build.bat` 的 JAVA_HOME 修正为 `C:\Program Files\Zulu\zulu-21`（旧路径 jdk-21.0.12 已不存在）；
- `plugin.yml` 两个产物共用（api-version 保持 '1.21'——Slimefun 8c866e3 自身声明
  "1.16" 且在 26.3 服正常运行，证明 Paper 26.3 接受旧 api-version）。

### 兼容性验证（编译期）

- Slimefun 源码 import 共 42 个，逐一核对在 8c866e3 里全部存在（`MultiBlockMachine`
  早已在 `core.multiblocks` 包，源码无需改动）；
- **mc26 源集一次编译通过、零错误零改动**——本插件用到的 Paper API 面
  （Display / EntityPotionEffectEvent / BlockData / PDC 等）在 26.3 里签名兼容。

### 运行期待验证（26.3 服实测）

- Slimefun 互操作（BlockStorage / ChestMenu / 注册顺序）；
- LogiTech 对接反射签名（`PostSetupTasks.startPostRegister` 等，新构建可能漂移；
  失败会静默降级为不对接，不影响启动）；
- Display 投影实体、SQLite 落库、事件行为。

### 升级说明

- 1.21.x 服：继续用 `standalone.jar`，无任何行为变化；
- 26.3+ 服：用 `standalone-mc26.jar`，需完整重启（不是 reload）；无配置/数据迁移。

---

## 2.1.10 — 2026-12-08

**主题：修复未装 LuckPerms 时整段加载中断（26.3 服首装实测暴露）。**

### 现象

未安装 LuckPerms 的服务器上，插件在加载阶段直接异常中断：

```
NoClassDefFoundError: net/luckperms/api/node/Node
    at ...load.Setup.loadAll(Setup.java:34)
```

`Setup.loadAll` 后面的全部内容（脚本注册、物品、机器、结构、GEO……）都没有执行。

### 根因

`util/Perms.java` 的 javadoc 里有一条错误断言：「引用都是 compileOnly，入口先判
`getPlugin("LuckPerms") != null`，缺失时不会 NoClassDefFound」。这条守卫写在
`init()` 方法**内部**，但 JVM 加载 `Perms` 类的**链接（验证）阶段**就要解析方法体里
引用的类型——`grant()` 里的 `Node.builder(...)` 让验证器必须加载
`net.luckperms.api.node.Node`，守卫根本没机会执行。

旧测试服一直装着 LuckPerms，类能正常解析，这颗雷从未暴露；26.3 新服没装 LuckPerms，
立刻引爆。**与 26.3 本身无关，1.21.x 未装 LuckPerms 的服同样会炸。**

### 修复：钩子类隔离（compileOnly 依赖的标准范式）

- 全部 LuckPerms API 类型引用挪进嵌套类 `Perms$Hook`（`create / check / grant`）；
- 外层 `Perms` 的字段与方法签名**零 LP 类型**，`init()` 先判插件在场，
  通过后才首次触碰 `Hook`（首次调用才触发它的加载与验证）；
- 没装 LuckPerms 时 `Hook` 永不加载，NCDFE 在结构上不可能发生。

产物级验证：`javap` 常量池核对——`Perms.class` 对 `net/luckperms` 的类引用为 **0**
（仅剩 `getPlugin("LuckPerms")` 用的字符串常量，解析字符串不触发类加载），
83 处类引用全部在 `Hook.class` 内。

### 兼容性

- 判定与发放行为完全等价（`has / hasAny / inGroup / admin / compiler / arenaBypass /
  grant` 签名未变，调用方零改动）；
- 1.21.x 与 26.3 均适用；装了 LuckPerms 的服行为不变，启动日志不变。

---

## 2.1.9 — 2026-12-08

**主题：大型结构（super_mb_machine）的朝向系统重做 + 判定规则放宽。**

### 朝向系统：收敛成唯一换算点

之前朝向换算散落在十几个地方，各自为政，表现为「投影朝北实际朝东」「填完说结构不完整」
「卫星方向半对半错」。这一版把它彻底收拢：

- **`SuperStructure.at()`** 成为**全类唯一的坐标换算点**：外部一律传「机器实际朝向」，
  内部减 `baseDir` 得到真正要旋转的步数。
- **`SuperStructure.matches()`** 成为**唯一的方块状态旋转点**，与 `at()` 用同一个 `d`。
- `checkStructure` / `collectMissing` / `scanCells` / `isFormed` / `cells` 不再各自算 `effective`。

### 新增 `base_dir`：yml 的导出朝向

`super_mb_machine.yml` 里每个结构可写 `base_dir`（`north/east/south/west`，默认 `north`），
表示这份 yml 是玩家朝哪个方向搭完导出的。三个开凿者结构都写 `east`（发射口朝东导出）。

`effective(actual) = (actual - baseDir) 取模 4`，于是无论 yml 朝哪导出、玩家朝哪放，
摆出来的结构恒等于配置。

### 判定规则：只认材质 + 形态

**投影和填充棒严格按 `block_data` 摆**（玩家照投影搭就能搭出一模一样），
**判定只认「这个位置有没有该有的方块」**：

| 参与比对 | 忽略 |
|---|---|
| 材质 | `facing`（楼梯/漏斗朝哪） |
| `type`（半砖 bottom/top） | `shape`（楼梯内/外角） |
| `half`（楼梯上/下半） | `axis` / 四向连接 / `waterlogged` |
| 粘液 id | `powered` / `triggered` / `slot_*_occupied` |

玩家自己搭时放歪朝向也算数。`type` / `half` 保留是因为它们决定「占哪半格」，
属于「有没有放对」而不是「朝哪放」。

### 卫星：朝向只认主体

- `SuperMbCore` 解析 `satellite_slots` 时调 `SuperMbRegistry.bindSatellite`，
  建立「卫星坐标 → 主体坐标」映射。
- `SuperMbRegistry.effectiveDir(loc)`：是卫星就取主体的 `dirOf`，否则取自己的。
- 卫星**怎么放都不影响**：位置由 offset 定，结构朝向由主体定。

### `dirOf` 优先读方块 facing

`dirOf` 的优先级改为：**方块自身 `facing`** → `TTHorizonDirection` → `NORTH`。

发射器/雕纹书架/钟这些有朝向的方块，玩家放的时候朝向就定了，读它最直观。
之前只读持久化数据，一旦没写进去（旧核心/写入失败），朝向永远 NORTH。

朝向读取加了 **BlockData 指纹缓存**，不再每 tick 读方块。

### 投影

- **默认显示全部未完成层**（原来默认只画最低一层，看着就是「残缺投影」）。
- **`MAX_CELLS` 48 → 128**（开凿者主体有效格就上百，48 会截成半截）。
- `Cell` 直接携带**已按当前朝向旋转好的 `block_data`**，`SmbPreview` / `placeSmbCell`
  不再各自二次旋转（按钮朝错方向就是这个导致的）。

### 其他

- `fromYaw` 修正 MC 的 yaw 约定：`yaw 0 = 南`、`90 = 西`、`180 = 北`、`270 = 东`
  （旧实现按数学角度写，整体差 180°）。
- `SuperMbCore` 的结构检查节流（对齐 superblock）：未成形 20 tick / 成形后 500 tick
  各扫一次，且只在玩家 48 格内 —— 之前 script 型核心每 tick 无条件全量扫描。
- 拉杆连点节流 90ms + 进度条增量更新。
- 未通电的地形探测器不可选定（列表标注 + 点击二次校验）。
- 探测器被拆后立即失效（材质 / sfId / owner 三重校验）。
- 删掉 `SuperMbSatellite.inheritDirectionFromNearbyCore`（被 `effectiveDir` 取代）；
  保留 `invalidateDir` / `invalidateCache` / `isDynamicState` / `stripDynamic` 作为备用 API。

---

## 2.1.7 补丁 — 2026-11-29

> 本轮全部来自实机反馈，按「玩家看到的现象 → 根因 → 改动」记录。

### 修复

#### ★ Boss 战背包返还**从移植起就没生效过**

`BossInventory.restore()` 第一行是 `if (!file.isFile()) return false;`，而
`backupFile()` 落在 `<dataFolder>/addon_configs/糖然科技/BOSS战/` —— 这个位置命中
`AddonPaths.docParts()` 的**文档库路由**，`writeJson()` 走的是 SQLite（`Store.save`），
**磁盘上根本没有 `.json` 文件**。

结果：备份写入"成功"、背包被清空，返还时永远在第一行静默返回 false。

同一原因还废掉了 `beginBackup()` 里的旧备份保护（`old.isFile()` 恒 false）——
上一轮没还的背包会被下一轮**直接覆盖**，物品永久丢失。

| 位置 | 原判定 | 现判定 |
| --- | --- | --- |
| `restore(Player, File)` | `!file.isFile()` | `!AddonPaths.docExists(file)` |
| `beginBackup(Player, BossState)` | `old.isFile()` | `AddonPaths.docExists(old)` |

`docExists()` 是配套 API：库可用查库、否则查文件，正好覆盖「迁移期文件还在」的情况。

另外把 `BossBattleScript.JoinListener.onJoin` 里的「还背包 + 清二阶段锁」从
`if (!BossFight.isActive(p))` 里提出来，改为**无条件执行**（对齐原 `BOSS战.js` L12667-12668）。
原来一旦战局状态因退出/重载残留在内存，`isActive` 仍为 true ⇒ 直接跳过返还。

#### Boss 战传送时客户端被踢（`Failed to decode packet 'set_equipment'`）

服务端**零异常**、玩家被客户端断开。根因是**盔甲纹饰**：本服 1.21.11 + ViaVersion
（客户端 1.21.4），`trim` 组件是两个注册表项引用（`material` + `pattern`），跨版本翻译翻坏后
客户端解不出整个 `set_equipment` 包；而该包只在实体被**重新追踪**时下发——传送正好触发。

- 去掉三处纹饰：`BossFightEntry.trimmed()`、`Zqx125Guardian.trimmed()`（QUARTZ+SILENCE）、
  `BossKatarina.katarinaArmor()`（EMERALD+RIB）。纹饰纯装饰、不影响属性。
- 新增 `BossFx.safeGear(ItemStack, String)`：下发前消毒（空/空气/数量越界），
  越界时修正并打 `[装备消毒]` 日志。6 个装备下发点全部改走它。

> 排查记录：先怀疑过「数量 ≤ 0」，加消毒后仍被踢；用
> `ItemStack#serializeAsBytes()` 转储字节确认三件甲只有 116~120 字节（无任何附加组件），
> 去掉纹饰后整场不再掉线。

#### 时间口径全线不一致（机器实耗是配置值的 2 倍）

`MachineRecipe` / `MachineFuel` 的构造参数**本身就是「秒」**，内部做 `this.ticks = seconds * 2`
（`javap` 实证）。移植时在调用方又乘了一次 2，导致双重转换。

| 位置 | 改动 | 结果 |
| --- | --- | --- |
| `Recipes.readOne` | 去掉 `* 2`，`seconds` 原样传入 | `seconds:12` → 实跑 **12 秒** |
| `GeneratorsLoader.readFuels` | `new MachineFuel(seconds, …)` | 燃料燃烧 = 配置秒数 |
| `Recipes.readOutputs` | `setTicks(tickRate)`（生成器的 `tickRate` 本身是粘液刻） | `tickRate:10` → **5 秒** |
| `TTRecipeMachine.produceWithoutInput` | `period = getTicks() * 10` 游戏刻 | 造物匣周期与 lore 一致 |

配套：`耗时` lore 改为显示秒（`getTicks()/2`，奇数刻显示 `.5` 而不是整数除成 `0`），
`RecipePreview` 与 `TTRecipeMachine` 同步。

#### 初章祭坛特效（4 个独立问题）

| 现象 | 根因 | 修法 |
| --- | --- | --- |
| 每次展示**两份**物品 | `dropItem(stack.clone())` 而配方 `amount: 2` | 展示物强制 `setAmount(1)`（等价原 JS 的 `asOneStack()`） |
| 跑到一半前几个被清空 | 观察者一拍读不到 `op` 就 `finish()`，且下一拍因进度已过阈值**不重建动画** | 加 10 拍（1 秒）空窗容忍 + 「正常走到终点」才立刻收尾 |
| 兜底计时提前一半 | `GAME_TICKS_PER_PROGRESS_UNIT` 写成 5（1 进度单位 = 1 粘液刻 = **10** 游戏刻） | 改为 10 |
| 收尾后后 3 份无人清理 | 兜底调 `anim::finish` 而不是 `finishAnimation(key)`，动画留在表里继续放料 | 改走 `finishAnimation`，并给 `syncProgress`/`revealNext` 加 `finished` 护栏 |

时间轴现为：8 份、每 4 秒一份（纯比例 1/8…8/8），第 32 秒一次性清场 + 岩浆声。
`content/super_multi_block_machines.yml` 的祭坛 `seconds: 32`。

#### 命轨织机单次工作 25 秒

`AutoTaixuHubScript` 原来用「tick 调用次数 % 20」计时，依赖「每秒恰好 tick 20 次」，
tick 频率一变实际耗时就漂移。改为墙钟节流：

```java
private static final long STEP_INTERVAL_MS = 5000L;   // 每 5 秒推进 20%
```

`PROGRESS_MAX=5` ⇒ 5 × 5 = **25 秒**一次完整工作，每次 20% 从音效池随机挑一个播放。

#### 脚本机器挖掉后内容物全丢

`ScriptMachineItem` 继承 `SlimefunItem` 而非 `AContainer`，而 `AContainer` 自带
`onBlockBreak()` 的 `BlockBreakHandler`——普通 `SlimefunItem` 没有。受影响的是
`machines.yml` 全部脚本机器（哈气收集器 6 格输出、甘霖神龛 36 格输出……）。

- `ScriptMachineItem` 挂 `BlockBreakHandler`，只把 **input + output 槽**的内容并入掉落表并清槽
  （装饰槽不碰——曾因把 status 装饰槽算进掉落，拆一次机器掉一块绿玻璃板）。
- `NativeScript` 新增 `default void onBreak(BlockBreakEvent, BlockMenu, List<ItemStack>)`
  钩子，默认空实现，需要清自身状态表的脚本覆写。

#### 控火 `TR_KH` 的 Shift+左键打不开异火界面

`ScriptItemListener` 为防误触（「挥一下糖精就吃一颗糖」）**整体丢弃左键**，
而 `YanhuoSelectionScript` 的头注释却假设 `onUse` 能收到左键——移植时的接口断层。

- `NativeScript` 新增 `default boolean wantsLeftClick() { return false; }`
- 派发器只在脚本显式声明时放行左键；`YanhuoSelectionScript` 覆写为 `true`
- 现有脚本一行未改，误触防护保留

### 新增

- **`pRFO` / `pickRandomFromOption`：从产物里随机挑 N 种**

  写在 `output` / `outputs` 的下一级，与编号产物并列：

  ```yaml
  output:
    pRFO: 2          # 从下面 4 种里随机挑 2 种
    1: { material_type: mc, material: mossy_cobblestone, amount: 4 }
    2: { ... }
  ```

  语义：**先**给每项掷一次 `chance`，**再**在幸存者里无放回抽 N 个；
  不足 N 个就给几个；一个都没过 chance 则本次不产出（输入照常消耗）。
  与 `chooseOne` **互斥**，同时写时告警并以 `pRFO` 为准。
  实现用部分 Fisher–Yates（只随机化前 N 位），不依赖整表 shuffle。

  适用范围：`recipe_machines` / `super_multi_block_machines` / `template_machines`
  （走 `readOne`）与 `mat_generators`（走 `readOutputs`）。
  `mb_machines`（`Map<ItemStack[], ItemStack>` 结构）与 `machines.yml`（脚本自管）不支持。
  LogiTech 堆叠机只能表达 `chooseOne`，`pRFO:1` 等价传递、`≥2` 退化为全部产出。

- **指南翻页返回：`TTNestedGroup` 记住每人停留的页码**

  Slimefun 的 `openItemGroup()` 对 `FlexItemGroup` 直接调 `open(player, profile, mode)`，
  **page 参数在这一步被丢弃**（字节码实证），所以「第 3 页进子分类 → 点返回」永远回第 1 页。

  改为按玩家记 `Map<UUID, Integer> lastPage`，并加 `PlayerQuitEvent` 清理钩子（走
  `ConcurrentHashMap.newKeySet()` 存实例、监听器只注册一次）。判据是
  `GuideHistory#size()`：`openMainMenu` 会 `clear()`，故 size==0 视为全新进入（第 1 页），
  `>0` 视为返回（恢复页码）。

- **大型结构填充棒：支持 RSC 系超多方块**

  原来只认 `TTSuperMultiBlockMachine`（糖然自己的 4 台）。参照原 `大型结构填充.js` 补回
  RSC 分支，**全程反射**（不 import 任何 RSC 类，没装 RSC 的服静默跳过）：

  `SuperMultiBlockManager.getCoreStorage()` → `SuperMultiBlock` → `getLocations()` /
  `getPart()` / `isFormedCached()` / `buildMultiBlock(player)`；部件的 `target` / `blockData`
  （protected）沿继承链 `getDeclaredField` 读取。

  顺序照搬原脚本：**先自己摆实体方块，再调 `buildMultiBlock` 写粘液数据**
  （RSC 对 `SlimefunMultiBlockPart` 只写数据、从不 `setType`，反过来会得到"能成型但方块是空气"）。

  不支持 `MultiBlockMultiBlockPart`（嵌套多方块）与 `CustomMultiBlockPart`（脚本定义），
  回执里如实说明。

- **`mob_drops.yml` 的刷怪蛋 lore 自动生成**

  `MobDropsLoader.namedEgg(entity, chance)` 在中间那颗刷怪蛋上写
  `&f击杀后有 &6{N}% &f概率掉落`，N 直接取 `chance` 字段（改掉率不必再改文本）。

### 移除

- 当天改动产生的死代码：`GAME_TICKS_PER_SLIMEFUN_TICK`、`STEP_SLIMEFUN_TICKS`、
  `Animation.progressPerSfTick`、`AutoTaixuHubScript` 的 `AGE`/`PERIOD`/`step()`、
  `StorageSpaceScript.slimefunItemButton`（3 处调用已改 `skullButton`）。
- 今天改过的文件里 **15 个无用 import**（`TTRecipe`、`BossBattleScript`、`BossEventRules`、
  `BossFightEntry`、`BossKatarina`、`BossPhaseThreeFour`、`BossPhaseTwo`、`BossTwin`、
  `Zqx125Guardian`）。

### 迁移注意

1. **所有机器的实际耗时变成配置值的 1/2**（之前被双重 ×2 拖成 2 倍）。
   `seconds:12` 现在真的跑 12 秒，guide 里也显示 12 秒。
2. **造物匣的 `tickRate` 是粘液刻**：`tickRate:10` = 5 秒。旧行为是 1 秒，节奏整体变慢，
   需要的话按 `目标秒数 × 2` 重新配。
3. **Boss 装备外观变化**：三处盔甲纹饰已移除（纯装饰）。
4. **Boss 战背包返还已修复**：升级前若有玩家背包"卡住"，其备份仍在 SQLite 里，
   该玩家下次进服会自动返还（`restoreOrphans` 启动扫描 + 加入事件）。
5. `pRFO` 与 `chooseOne` 不能同时写。

### 构建

```
gradlew build --no-daemon --console=plain
BUILD SUCCESSFUL
产物：build\libs\TangranTech-2.1.7-standalone.jar
```

---

## 2.1.7 — 2026-11-28

当前 `build.gradle.kts` / `plugin.yml` 里的版本号：`2.1.7-standalone`。

### 移除

- **`content/items.yml`：删除 `Tr_zwf`**
  初章材料组（`Tr_czcl`）里的空白玻璃板占位物品（`name: ' '` + 无 lore + `placeable: false`）。
  它原本的作用是在物品列表里插一个"看起来是空的格子"制造间隔。全项目扫过 `.yml` / `.java` / `.json` / `.md`，
  **除自身定义外零引用**（无配方、无 `menus.yml` 引用、无脚本），删除不影响任何玩法。
  原注释记录的坑（`item_group` 曾误写成 `Tr_jcwzhq`，那是 `type: button`，会抛
  `You cannot add items to a FlexItemGroup!` 导致注册被跳过）随该物品一并移除。

- **`content/groups.yml`：删除 `Tr_cdtl`「菜单头颅」分组**
  `type: seasonal` / `month: 7` 的隐藏分组，只为承载下面三个假物品而存在。

- **`content/items.yml`：删除 `Tr_洞天福地` / `Tr_福地生珍` / `Tr_灵圃`**
  三个 `material_type: skull_hash` 的假物品，作用是给储物空间的三个菜单按钮提供头颅贴图。

  > **为什么要删**：RSC 版 JS 无法直接给头颅设纹理（旧 `skullItem()` 走 NMS 反射
  > `CraftMetaSkull`，1.21 已失效），只能建假物品再按 sfid 引用。原生化后可以直接用
  > dough 的 `PlayerSkin.fromBase64` + `PlayerHead.getItemStack` 造头颅，不需要这套中转。

### 新增

- **`ItemsLoader`：支持 `hidden: true` 字段**
  物品照常注册（`SlimefunItem.getById` 查得到、可参与配方、可被其它配置引用），
  但注册后从所属分组的物品列表里移除（`ItemGroup#remove`），玩家在指南界面看不到它。

  ```yaml
  Tr_某个物品:
    item_group: Tr_czcl
    item: ...
    hidden: true      # 注册但不进分组显示
  ```

  适用场景：纯中间产物、内部占位物品、只给脚本用的物品。

  > ⚠️ **注意**：分组页面是 Slimefun 按 `getItems()` 顺序**自动排版**的，
  > 所以"隐藏"等于该位置**不再占格**，后面的物品会往前顺移。
  > 想让界面**留白**不能靠隐藏物品实现 —— 那需要自绘菜单（`menus.yml` 固定槽位）。

### 修复

- **`StorageSpaceScript`：三处菜单按钮改用 base64 直接造头颅**
  受影响的三处：

  | 位置 | 按钮 | 原实现 | 现实现 |
  | --- | --- | --- | --- |
  | `buildMainMenu` · `FUDI_MAIN_SLOT` | 洞天福地 | `slimefunItemButton("TR_洞天福地", …)` | `skullButton(SKULL_DONGTIAN, …)` |
  | `buildDongtianMenu` · `FUDI_CATEGORY_SLOT` | 福地生珍 | `slimefunItemButton("TR_福地生珍", …)` | `skullButton(SKULL_FUDI_SHENGZHEN, …)` |
  | `buildDongtianMenu` · `LINGPU_BUTTON_SLOT` | 灵圃 | `slimefunItemButton("TR_灵圃", …)` | `skullButton(SKULL_LINGPU, …)` |

  具体改动：
  - 新增 import：`...libraries.dough.skins.PlayerHead`、`PlayerSkin`
  - 新增 3 个 `private static final String SKULL_*` 常量（值与原先那三个假物品**完全一致**）
  - 新增 `skullButton(String base64, String name, List<String> loreLines)`，
    与既有的 `slimefunItemButton()` 并列；纹理解析失败时回落 `Material.PLAYER_HEAD`，
    保证按钮仍可见可点
  - 3 处调用点改为传常量

  路径与 `load/Read.java` 处理 `material_type: skull_base64` 用的是同一套 API，
  不涉及 NMS 反射，1.21.x 下正常。

- **`gradle.properties`：`org.gradle.java.home` 改成本机 JDK**
  原来指向作者机器的 `C:/Program Files/Zulu/zulu-21`，在别的机器上直接报
  `Java home supplied is invalid`，`一键构建.bat` 无法使用。
  已改为 `C:/Program Files/Java/jdk-21.0.12`（文件注释本就写明「换机器时改这一行」）。

  > 换机器/换 JDK 时记得同步改这一行；或者删掉该行改用 `JAVA_HOME` 环境变量。

### 迁移注意

- 服务器上若已有玩家持有 `TR_ZWF`（原 `recipe_type: NULL`，正常玩法拿不到，只可能是
  `/sf give` 发过），升级后该物品会变成"未知物品"。风险很低，但升级前可以先查一遍背包。
- 三个菜单按钮的**显示效果不变**（同一份 base64 纹理），只是不再依赖假物品。
  若按钮变成 Steve 头或普通玩家头颅，说明 `PlayerSkin.fromBase64` 解析失败，
  看启动日志有没有 `Failed to load skin` 之类。

### 构建

```
gradlew build --no-daemon --console=plain
BUILD SUCCESSFUL
产物：build\libs\TangranTech-2.1.7-standalone.jar（无需再复制，直接部署到 server\plugins\）
```

`compileJava` 8 个警告均为既有的过时 API（`GameRule.DO_*`、`AbstractArrow#setKnockbackStrength`），
与本次改动无关。

---

## 历史版本

2.1.7 之前的版本没有独立 changelog，改动记录散见 `转化报告.md`，按章节/批次组织：

| 章节 | 内容 |
| --- | --- |
| 三 | 脚本移植进度（32 / 32 已接入） |
| 四 | 本轮修掉的真实缺陷 |
| 六 | 1.21.x API 适配清单（javap 实测） |
| 九 | 堆叠机 / BOSS战 的类拆分方案与各批次落地记录 |
| 十一 | 静态检查 · 性能审查 · 界面审计 · 结构整理（含指南渲染的多轮实机修复） |