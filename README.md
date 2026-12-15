# Rogue Engine（维度沙箱）

[![Minecraft](https://img.shields.io/badge/Minecraft-26.3-3C8527)](https://www.minecraft.net/)
[![Fabric](https://img.shields.io/badge/Fabric-Loader%200.20.1-1976D2)](https://fabricmc.net/)
[![NeoForge](https://img.shields.io/badge/NeoForge-26.3.0.119-a87e38)](https://neoforged.net/)
[![Java](https://img.shields.io/badge/Java-25-orange)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-CC0--1.0-lightgrey)](LICENSE)

**一个运行在 Minecraft 26.3 服务端上的动态箱庭维度引擎，同时支持 Fabric 与 NeoForge。**

在同一份存档中创建、传送、刷新、归档和销毁独立箱庭。地形、边界、地图集、玩家背包与场景快照均由数据包驱动，核心玩法不需要玩家安装客户端模组。

---

## 功能一览

- **动态箱庭维度**：创建、传送、疏散、归档、恢复和永久销毁，全部保存在同一存档中。
- **数据包驱动**：Profile、世界生成模板、地图场景、地图集和快照均可由数据包定义。
- **世界生成工具**：噪声随机化、圆形/椭圆边界、虚空/基岩边界、中央浮岛、自定义分层与确定性矿石。
- **随机地图集**：创建时从固定场景中确定性抽取，支持手动刷新、离开后刷新和每玩家状态重置。
- **场景快照**：保存方块、方块实体、非玩家实体和乘客关系，支持区域捕获与逐区块放置。
- **存档导入**：从 Minecraft 26.3 存档文件夹或 ZIP 安全导入指定维度区域。
- **玩家物品隔离**：按玩家和箱庭独立保存背包、装备与末影箱（`schema_version` ≤ 3 由 `inventory` 开关决定，v4 起仅在箱庭拥有自己维度时生效）；销毁箱庭时外部物品栏会被保留，并在玩家回来时归还。
- **维度家族**：箱庭可拥有一整份自己的下界/末地乃至第三方模组的维度，成员按需创建、彼此隔离；不拥有时则共享外界维度并按玩家归属记录返回。
- **第三方持久化策略与可选隐藏**（默认全部保持现状）：`independent_dimensions.persistence.foreign_saved_data` 控制别的模组写进箱庭目录的 per-level `SavedData` 是否落盘（`keep`/`volatile`）；`independent_dimensions.visibility` 可把箱庭从 `getAllLevels()`/`levelKeys()` 的全服扫描里隐藏（`visible`/`hidden`，默认关）；两者都不隔离按方块组织的跨维度物流网络。
- **调用方访问隔离（B+C，默认关）**：`engine.json` 的 `access_isolation_enabled` 开启后，所有隐藏维度（启用的箱庭 ∪ `isolated_dimensions`）对**非白名单第三方模组**不可见——`getLevel` 命中隐藏键返回 `null`、整维度枚举返回过滤视图，在解析期就断开「发现式」跨维链入；`exempt_accessor_mods` 是知情放行的白名单，原版与本模组恒可见。归属只看直接调用方，箱内玩法与合法间接流程零影响；这是构造式围堵而非强制沙箱，拦不住已入驻箱内的方块实体与 `player.level()` 直引用。
- **可配置独立重生点**：按 Profile 启用箱庭内个人重生点，强制疏散仍返回进入前的外部重生点。
- **可选客户端工具**：Mod Menu 配置界面、本地数据包编辑、ZIP 导入导出和地图俯视预览。
- **服务端安全机制**：原子写入、catalog/WAL、崩溃恢复、隔离区和销毁二次确认。

---

## 环境要求

| 项目 | 要求 |
|---|---|
| Minecraft | **26.3** |
| 加载器 | Fabric Loader **0.20.1+** 或 NeoForge **26.3.0.119+**（同一份 `common` 源，两套入口） |
| Fabric API | **0.167.0+26.3**（仅 Fabric 侧运行需要） |
| Java | **JDK 25+** |
| 客户端 | 原版客户端即可使用核心功能 |
| 可选客户端 | Fabric 侧 Mod Menu **21.0.1**，用于配置和数据包编辑；NeoForge 用其自带模组列表入口打开同一份配置界面 |

> 当前只保证 Minecraft 26.3。26.2、26.4 及其他版本需要重新移植，不能直接替换 JAR。

---

## 快速开始

### 1. 安装服务端

将构建产物放入服务端 `mods` 目录：

```text
mods/
├─ rogueengine-1.0.0.jar
└─ fabric-api-0.167.0+26.3.jar
```

使用 Java 25 启动 Fabric 服务端。

首次加载时模组会在配置目录下建好自己的骨架，不需要先跑任何命令：

```text
config/rogueengine/
├─ prebuilt/          # 编译产物与索引，可整份从别的实例拷来
├─ prebuilt-source/   # 导入的存档区域，也可整份从别的实例拷来
└─ datapacks/         # 界面保存与 RCON 导入的本地数据包
```

配置目录本身由加载器决定（Fabric 与 NeoForge 都是实例根目录下的 `config/`）。写不进去只会在日志里留一条带路径的
警告，不会拦住启动。两个设置文件不由骨架生成：`permissions.json` 在服务端首次启动时写入默认档位，`diagnostics.json`
只在有人手动写下后才存在，见命令权限配置说明。

### 2. 创建第一个箱庭

进入游戏或使用 RCON 执行：

```mcfunction
/rogueengine profile list
/rogueengine instance create rogueengine:central_island 我的浮岛
/rogueengine instance list
```

记录命令返回的箱庭 UUID，或直接使用创建时指定的名称传送：

```mcfunction
/rogueengine instance teleport 我的浮岛
```

离开并归档：

```mcfunction
/rogueengine instance evacuate <box>
/rogueengine instance archive <box>
```

之后可随时恢复：

```mcfunction
/rogueengine instance restore <box>
```

### 3. 可选：打开配置界面

客户端安装 Mod Menu 21.0.1 后，在模组列表中找到 **Rogue Engine**：

- 在一棵折叠树里编辑身份、世界生成模板与维度 Profile；分组与字段来自描述符，新增字段要同步改 `ConfigSchema` 与三份语言文件。
- 直接编辑两棵子树的完整 JSON。
- 保存本地数据包。
- 导入/导出 ZIP。
- 预览快照或结构地图。
- 在同一界面调整命令权限档位（单人可写，连远程服务器时只读）。

本地数据包目录（首次加载即存在）：

```text
config/rogueengine/datapacks/
```

---

## 工作原理

```text
数据包 / 本地工具
        │
        ▼
Profile + WorldGenTemplate + MapPool
        │
        ▼
创建时解析并保存自包含实例快照
        │
        ▼
动态 LevelStem + ChunkGenerator
        │
        ▼
同一存档中的独立箱庭维度
        │
        ▼
玩家传送 / 场景放置 / 背包隔离 / 刷新恢复
```

每个箱庭创建时都会固定自己的生成器、种子、地图选择和刷新状态。之后修改原模板，不会影响已经创建的箱庭。

---

## 核心概念

| 概念 | 作用 |
|---|---|
| **Profile** | 定义维度类型、生成器、种子、出生点、硬世界边界、背包策略和独立重生点策略 |
| **WorldGenTemplate** | 定义噪声随机化、地形边界、浮岛或地图集生成参数 |
| **MapScene** | 定义一个固定场景，可使用结构模板或场景快照 |
| **MapPool** | 定义创建箱庭时可抽取的场景集合 |
| **MapSnapshot** | 单文件 gzip NBT，保存区域方块、方块实体和非玩家实体 |
| **RulePack** | 一个箱庭的玩法数值：难度、经典 gamerule、环境属性、实体属性词条，由 Profile 的 `rules` 引用 |
| **Instance** | 已创建的动态箱庭维度及其持久化状态 |
| **Catalog / WAL** | 服务端实例目录与崩溃恢复日志 |

---

## 内置内容

模组内置以下 Profile 与同名模板：

| ID | 用途 |
|---|---|
| `rogueengine:noise_chaos` | 确定性噪声参数随机化 |
| `rogueengine:full_chaos` | 更强烈的密度与气候扭曲 |
| `rogueengine:preset_chaos` | 从预设参数中随机选择 |
| `rogueengine:bounded_noise` | 圆形/椭圆地形边界 |
| `rogueengine:central_island` | 单岛中央浮岛 |
| `rogueengine:central_island_layers` | 自定义表层、土层、岩石和矿石 |
| `rogueengine:map_pool` | 结构地图随机地图集 |
| `rogueengine:map_pool_snapshot` | 快照地图随机地图集 |

内置一个示例规则包 `rogueengine:brutal`（难度 `hard` + 关闭 `keep_inventory`/`pvp`/`mob_griefing` 与袭击触发 + 僵尸血量 -6），可在 Profile 的 `rules` 里直接引用。

---

## 命令

命令根节点为 `/rogueengine`。

箱庭命令的 `<box>` 参数接受 UUID 或名称。名称匹配忽略大小写和首尾空白；含空格的名称使用引号。新创建的显式名称必须唯一，省略名称时自动生成 `New Box`、`New Box 2` 等默认名称。已销毁箱庭的名称可以复用。

### 查询

```mcfunction
/rogueengine profile list
/rogueengine instance list
/rogueengine instance info <box>
```

### 箱庭生命周期

```mcfunction
/rogueengine instance create <profile> [name]
/rogueengine instance teleport <box>
/rogueengine instance evacuate <box>
/rogueengine instance archive <box>
/rogueengine instance restore <box>
/rogueengine instance reset <box>
```

示例：

```mcfunction
/rogueengine instance teleport Central Island
/rogueengine instance archive central_island
```

`<box>` 是贪婪字符串参数，因此含空格或中文的名字可以直接输入，加引号也可以（一对首尾引号会被忽略）。唯一例外是 `admin destroy confirm <box> <token>`：它后面还跟参数，多词名字必须加引号。名字本身含有半角双引号或反斜杠时只能用 UUID 定位。

预编译尚未完成时，`instance create` 不会拒绝，而是返回 `Box creation queued: <name>` 并在编译完成后自动创建，原名与首次抽到的地图保持不变。挂起只存于内存：上限 8 项、超时 10 分钟，停服或重启即丢弃，需重新发起。`map prebuilt status <id>` 会多报一行等待该编译的挂起数量与最早到期剩余秒数。

### 地图集

```mcfunction
/rogueengine instance create <profile> create-map <scene1,scene2>
```

### 场景快照

```mcfunction
/rogueengine map snapshot capture <snapshot_id> <from> <to>
/rogueengine map snapshot import <snapshot_id> <source> <dimension> <from> <to> <include_entities> <include_block_entities>
```

### 预编译场景（大区域）

```mcfunction
/rogueengine map prebuilt import <source_id> <save_folder_or_zip> <from_chunk_x> <from_chunk_z> <to_chunk_x> <to_chunk_z> <anchor_chunk_x> <anchor_chunk_z>
/rogueengine map prebuilt compile [<source_id>]
/rogueengine map prebuilt status <source_id>
/rogueengine map prebuilt list
/rogueengine map prebuilt prune
```

坐标全部以**区块**为单位。预编译在后台静默进行：模组加载时扫描内置资源与已导入源，进世界/数据包重载后补扫，
产物与索引存在实例级 `config/rogueengine/prebuilt/`，因此创建与重置只需字节复制。

### 管理

```mcfunction
/rogueengine admin datapack import <pack_name> <zip_path>
/rogueengine admin destroy prepare <box>
/rogueengine admin destroy confirm <box> <token>
/rogueengine admin destroy force <box>
/rogueengine admin destroy cancel <box>
/rogueengine admin recover
/rogueengine admin stats
/rogueengine admin permissions reload
/rogueengine admin diagnostics reload
/rogueengine admin instance rule set <box> <rule> <value>
/rogueengine admin instance rule get <box> <rule>
/rogueengine admin instance rule list <box>
/rogueengine admin instance rule list all <box>
/rogueengine admin instance rule reset <box>
/rogueengine admin instance difficulty set <box> <name>
/rogueengine admin instance difficulty get <box>
/rogueengine admin instance attribute disable|enable <box> <modifier_id>
/rogueengine admin instance environment get <box>
```

`admin instance ...` 读写的是箱庭自己的**规则覆盖层**（`<world>/data/rogueengine/rules/<instanceId>.json`）：它只记与快照不同的稀疏 diff，因此升级数据包里的规则包后，未被命令改过的项会自动跟进新值。原版 `/gamerule` 在箱庭内也会落进同一份覆盖层。`attribute disable|enable` 的 `<modifier_id>` **必须是这个箱庭的快照声明过的 id**（enable 还额外接受覆盖层里已记着的 id，否则换包之后那一条就永远关不回去）；命令在刷新计划之后立刻对场内实体摘/挂同一批词条，所以开关是当场生效的，不等实体重新进场。这三类写入与创建/归档/还原/销毁/`instance reset` 共用同一把 `runtime.mutate` 闸门：闸门被占住时命令直接拒绝并说明占住它的是哪一种窗口，而不是在别人的重建中途插进去做一次读-改-写。原版 `/difficulty` **不会**——它只写服务端全局难度，在箱庭里执行也一样；箱庭难度要么由规则包钉住、要么用 `admin instance difficulty set` 覆盖，没声明难度的箱庭则跟随全局值。

`rule get` 与 `rule list` 在值后面标出来源层：`(override)` 覆盖层写过、`(pack)` 规则包声明过、`(global)` 谁都没动、继承服务端。箱庭的规则表本身是全局表的一份完整镜像，所以默认列表只给前两层（页脚说明藏了多少条），`rule list all <box>` 才把继承值一并列出——`all` 只能写在箱庭引用**前面**，因为引用在行尾是贪心读取的，尾随的 `all` 会被当成名字的一部分。

`rule get minecraft:spawn_monsters` 还会补一句 `[spawn latch=false]`：原版把这条规则另存了一份在 `ServerChunkCache` 里，真正决定刷不刷怪的是那一份，而本模组压掉了原版的服务器级通知，重导落在箱庭自己的写缝隙上。两个数一起打出来，闸门跟不上规则的那一刻才看得见。`rule set` 同样带这句。

`rule get <box> <rule>` 在箱庭自己不一致时会另起一行 `Warning:`——覆盖层记的值与本体在用的值不同，或某颗卫星在用的与本体不同。这条报警不是可选装饰：在卫星里执行原版 `/gamerule` 写的是同一份覆盖层文件、却不会回头改本体的实时视图，只报本体那一份就会把一个已经分歧的箱庭说成一致的。

`environment get <box>` 读的是规则包的 `environment` 层：列出包声明了哪几条环境属性、每条在维度层现在答成什么值（箱庭未加载时只报声明），并说明这一层的代价——施加时整份环境系统被重建为「原版默认层 + 本包的常量层」，别的模组往这个维度加过的层不会被保留。这一层是只读的：覆盖层文件里没有 `environment` 段，运行期改它等于改一次下次加载就失效的开关。

`admin destroy force` 跳过确认令牌，单步销毁一个已归档箱庭，供整合包无人值守使用；它仍然先归档、仍然走隔离，产物可恢复。

销毁**不会让玩家丢东西**：玩家会话记录（`<world>/data/rogueengine/inventories/<玩家>/<箱庭>.dat`）只是被**复制**进隔离区，原件留在原位。玩家下次上线时自动拿回进箱前的外部背包，箱内那一份作废；销毁时仍在线的玩家当场就会拿回并收到提示。

`admin destroy confirm <box> <token>` 的 `<box>` 后面还跟着 `<token>`，因此它是唯一必须给多词名字加引号的一条：`/rogueengine admin destroy confirm "Central Island" <token>`。

`admin diagnostics reload` 重读服务端本地 `config/rogueengine/diagnostics.json`：该开关让传送、创建、刷新这些跨 tick 的后台工作把进度写进日志，用来定位一次卡住的传送到底卡在哪一步。默认关闭，文件也只在有人写下后才会存在。

### 权限说明

命令所需的权限档位由服务端本地文件 `config/rogueengine/permissions.json` 决定，可按下述两档整体调整，无需改代码。

- 查询、创建、传送、疏散、归档、恢复、重置、地图集、场景快照捕获与导入、预编译查询与 compile：`non_admin_command_level`，默认 `moderators`（OP 1）。
- 永久销毁、恢复扫描、统计、本地数据包 ZIP 导入、权限重载、诊断重载、规则覆盖层（`admin instance ...`）：`admin_command_level`，默认 `owners`（OP 4）。
- `map snapshot import`、`map prebuilt import`、`map prebuilt prune`、`admin datapack import` 除档位外还要求命令源没有实体，即只能由控制台、RCON、命令方块或数据包函数触发，因为它们读写服务器本地文件。
- 控制台与 RCON 始终处于 `owners` 档，因此降低档位不会影响它们；命令方块与数据包函数处于 `gamemasters` 档，只有把 `admin_command_level` 降到 `gamemasters` 才能执行管理类命令。
- 销毁的二次确认绑定到发起 `prepare` 的命令源：玩家必须由同一在线玩家确认；无玩家的命令源绑定到服务器实例，因此控制台、RCON、命令方块和数据包函数都能独立完成 `prepare` → `confirm` 整条链路。
- 坏配置一律回到内置默认值，服务端既不会起不来，也不会因此放宽权限。

---

## 数据包

### 目录结构

```text
data/<pack_namespace>/rogueengine/
├─ profile/<profile_id>.json
├─ worldgen_template/<template_id>.json
├─ map_scene/<scene_id>.json
├─ map_pool/<pool_id>.json
├─ map_snapshot/<snapshot_id>.nbt
└─ rulepack/<rulepack_id>.json
```

原版结构模板使用：

```text
data/<pack_namespace>/structure/<structure_id>.nbt
```

### Profile 示例

```json
{
  "schema_version": 2,
  "dimension_type": "minecraft:overworld",
  "generator": {
    "kind": "template",
    "id": "rogueengine:central_island"
  },
  "seed": {
    "mode": "fixed",
    "value": 123456789
  },
  "spawn": {
    "mode": "fixed",
    "x": 0.5,
    "y": 129.0,
    "z": 0.5,
    "yaw": 0.0
  },
  "border": {
    "center_x": 0.0,
    "center_z": 0.0,
    "initial_size": 512.0,
    "warning_blocks": 16.0
  },
  "inventory": {
    "bring_on_enter": true,
    "take_on_exit": true
  }
}
```

箱庭 Profile 可通过 `"respawn": {"independent": true}` 启用独立个人重生点。启用后，床、重生锚和 `/spawnpoint` 设置的箱庭重生点用于死亡重生；`/rogueengine instance evacuate` 仍返回进入箱庭前保存的外部重生点。默认关闭，旧 Profile 行为不变。

重生点本身能不能用仍由原版判定：`/spawnpoint` 写下的格子下方必须有可站立的方块，否则原版认为该重生点无效并回退到世界出生点。箱庭只决定要不要采用箱庭内的重生点，不接管这条原版校验，因此站在方块顶面（例如箱子上一格）直接 `/spawnpoint @s` 会留下一个无效点。

### 维度家族（`schema_version` 4）

`schema_version` 4 把「背包怎么算」与「箱庭是否拥有自己周围的维度」合并成一个总开关 `independent_dimensions`：

```json
{
  "schema_version": 4,
  "dimension_type": "minecraft:overworld",
  "generator": {"kind": "stem", "id": "minecraft:overworld"},
  "seed": {"mode": "random"},
  "spawn": {"mode": "search", "radius": 32},
  "border": {"center_x": 0.0, "center_z": 0.0, "initial_size": 512.0, "warning_blocks": 16.0},
  "respawn": {"independent": true},
  "independent_dimensions": {
    "enabled": true,
    "family": ["rogueengine:nether", "rogueengine:end"],
    "inventory": {"bring_on_enter": false, "take_on_exit": true}
  }
}
```

- `enabled: true` 的箱庭拥有自己的一族维度：本体 `rogueengine:instance/<hex>` 之外，每个声明的角色各有一颗卫星 `rogueengine:instance/<hex>/<role namespace>/<role path>`，按需加载、彼此不可见，与原版下界/末地也互不可见（箱庭自己的末地有自己那条龙）。
- 哪些外界维度可以被拥有，由可重载注册表 `rogueengine:family_role` 声明——第三方模组只写一个数据包条目就能让自己的维度加入家族，本模组不需要为它改一行代码。内置两条：`rogueengine:nether`、`rogueengine:end`。
- `enabled: false` 时箱庭里的门进的是全服共享的下界/末地，回来靠**玩家归属记录**：返程回当初走出去的那扇门口，卫星死亡与末地返回回箱庭重生点。
- `inventory` 两个开关只在 `enabled: true` 时生效；共享维度的箱庭不为玩家保存背包副本。
- 旧档案（`schema_version` ≤ 3）照旧加载：`enabled` 由 `respawn.independent` 与背包开关推导，`family` 推导为空——于是**不会凭空多出卫星**，其门仍通向全服那两份维度，要接管就得升级到 v4 并声明家族。

字段逐项参考见数据包制作指南的 3.1 与 3.9 节，边界与原版兼容清单见 11 节。

### 生成器类型

| `generator.kind` | 说明 |
|---|---|
| `stem` | 引用原版或数据包中的 `LevelStem` |
| `inline` | 直接使用 Minecraft 26.3 `ChunkGenerator.CODEC`，可表达超平坦、固定生物群系和噪声生成器 |
| `template` | 使用本模组模板，支持随机地形、边界、浮岛和地图集 |

`template` 地形生成器当前要求 `NoiseBasedChunkGenerator`。如果需要超平坦或固定生物群系，请使用 `inline` 或自定义 `stem`。

### 自定义维度参数

Profile 通过 `dimension_type` 引用维度类型。数据包可以自定义：

- 高度、最低 Y、坐标缩放。
- 天空盒、雾、天空光和环境光。
- 太阳/月亮角度、月相、星星亮度、云层高度。
- 固定时间、时间线和默认时钟。
- 怪物生成规则等。

降雨和雷暴目前由原版天气系统管理，Profile 中没有直接配置项。


---

## 客户端工具

安装 Mod Menu 后，可打开 **Rogue Engine** 配置界面：

- 一棵由描述符驱动的折叠树：身份、世界生成模板、维度 Profile 三个分组，可折叠、可滚动。
- 六个内置地形模板快捷加载，本地模板改为下拉。
- 两棵子树的完整 JSON 多行编辑器。
- 本地原子保存。
- 数据包 ZIP 安全导入/导出。
- 命令权限面板：写服务端本地 `config/rogueengine/permissions.json`，连远程服务器时只读且不回显档位数值。
- 场景快照和结构 NBT 的俯视预览。
- 旋转与镜像切换。


专用服务器也可通过 RCON 导入本地数据包：

```mcfunction
/rogueengine admin datapack import my_pack /path/to/my_pack.zip
```

---

## 开发

### 构建

Windows：

```powershell
$env:JAVA_HOME='<JDK 25 home>'
.\gradlew.bat :fabric:build
.\gradlew.bat -PbuildNeoforge=true :neoforge:build
```

Linux / macOS：

```bash
export JAVA_HOME=/path/to/jdk-25
./gradlew :fabric:build
./gradlew -PbuildNeoforge=true :neoforge:build
```

`neoforge` 模块只有在命令行带 `-PbuildNeoforge=true` 时才加入构建，缺省构建只含 Fabric。

### 开发服务器

```powershell
.\gradlew.bat :fabric:runServer
.\gradlew.bat -PbuildNeoforge=true :neoforge:runServer
```

### 构建产物

```text
fabric/build/libs/
├─ rogueengine-1.0.0-fabric.jar
└─ rogueengine-1.0.0-fabric-sources.jar
neoforge/build/libs/
├─ rogueengine-1.0.0-neoforge.jar
└─ rogueengine-1.0.0-neoforge-sources.jar
```

- `rogueengine-<version>-fabric.jar` / `-neoforge.jar`：运行所需发布模组，各自以加载器自己的 jar-in-jar 路径内嵌 commons-compress（Fabric 为 `META-INF/jars/`，NeoForge 为 `META-INF/jarjar/`）。
- `-sources.jar`：可选源码包，仅用于开发或发布附属工件，不是运行依赖。

---

## 项目结构

```text
common/src/main/java/       loader 中立的服务端与通用逻辑
common/src/client/java/     共享客户端逻辑（配置屏幕、地图预览）
common/src/main/resources/  共享 mixin 清单（common / visibility / isolation）和内置数据包
fabric/src/main/java/       Fabric 入口与 FabricPlatform
fabric/src/main/resources/  fabric.mod.json、rogueengine-fabric.mixins.json
fabric/src/client/java/     Mod Menu 集成
neoforge/src/main/java/     NeoForge 入口、平台实现与客户端集成
neoforge/src/main/resources/META-INF/neoforge.mods.toml
```

---

## 兼容性与限制

- 仅保证 Minecraft **26.3**；升级前必须重新验证维度协议、Mixin、世界生成和客户端 API。
- 核心玩法不需要客户端安装本模组；Mod Menu 仅用于配置和数据包编辑。
- 移除模组前必须先疏散并归档所有箱庭。
- `/execute in` 不保证识别运行时维度键，请使用本模组传送命令。
- 存档导入只接受当前 26.3 `DataVersion`，不执行 DataFixer。
- 暂不支持整维度扫描和地图快照 ZIP 导出。
- 任务进度、成就和统计仍属于整个存档共享。
- 当前命令在服务端线程同步串行执行，不维护异步操作队列。

---

## 许可证

本项目使用 [CC0-1.0](LICENSE) 许可证。
