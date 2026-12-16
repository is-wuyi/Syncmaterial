# AGENTS.md

This file provides guidance to Codex (Codex.ai/code) when working with code in this repository.

## 项目概述

**SyncMaterial** — Litematica/Syncmatica 的增强模组，为服务器共享原理图提供材料统计和团队协作收集功能。

- **平台**: Fabric（Minecraft 1.21.7、1.21.8、26.2，同一开发线）
- **Java**: 构建 JVM 25；共享模块及 1.21.x 编译目标 21，26.2 目标 25
- **构建**: Gradle 9.8.2 + Fabric Loom 1.19.4 + Stonecutter 0.10
- **版本依赖**: 见 `versions/<Minecraft>/gradle.properties`，不能用 26.2 构件替代 1.21.x 构件
- **共享依赖**: SQLite JDBC 3.45.1.0；业务模块位于 `shared/`，禁止 Minecraft/Fabric/可选模组依赖
- **当前后端**: beta.20（WP10）起只保留 Foundation 单后端并默认启用；旧业务实现、旧测试层与旧运行（legacy／optional-legacy）已删除，不恢复第二套业务接线或默认后端回退。
- **发布状态**: 2026-12-16 用户授权 WP10 实际退场并明确：旧库不迁移、历史兼容与正式发布延后；全部任务完成前不 tag／release，也不做正式服切换。

多版本源码、detached 构建与测试矩阵见 [`docs/rewrite/multiversion.md`](docs/rewrite/multiversion.md)；区域扫描见 [`docs/rewrite/area-scanning.md`](docs/rewrite/area-scanning.md)；团队管理见 [`docs/rewrite/team-management.md`](docs/rewrite/team-management.md)。旧 LTS 分支仅作历史参考，新功能和修复不再人工跨版本分支移植。

完整重构的进度、有效决策、下一批边界与验收记录统一维护在 [`docs/rewrite/progress.md`](docs/rewrite/progress.md)。开始新批次、确认重要决策、完成验收或提交／推送／CI 后同步更新；建议、待决策与已实现事实分开，不能把批次完成当成完整重构完成。

## 构建命令

```bash
JAVA_HOME=<Java25> ./gradlew buildAllVersions        # 三节点发行 jar
JAVA_HOME=<Java25> ./gradlew checkAllVersions        # 共享纯测 + 平台/服务端回归
JAVA_HOME=<Java25> ./gradlew testAllClients          # 三运行时客户端回归
JAVA_HOME=<Java25> ./gradlew testOptionalDependencies # 缺可选依赖的 Foundation 启动验证
JAVA_HOME=<Java25> ./gradlew :26.2:runClient          # 单节点客户端调试
JAVA_HOME=<Java25> ./gradlew :1.21.8:runServer        # 单节点专服调试
```

产物位于 `versions/<Minecraft>/build/libs/SyncMaterial-<Minecraft>-<mod_version>.jar`。

## 测试

```bash
./gradlew :shared:test                              # 无 Minecraft 的纯业务测试
./gradlew :26.2:test                                 # 公共平台单测（含协议／codec／wire 契约）
./gradlew :26.2:runFoundationGameTest                 # Foundation 服务端 GameTest
./gradlew :26.2:runFoundationClientGameTest           # Foundation 客户端 GameTest
./gradlew :26.2:runOptionalFoundationGameTest :26.2:runOptionalFoundationClientGameTest
```

- 纯业务测试在 `shared/src/test/java`，不得加载 Minecraft/Fabric；公共平台单测在根 `src/test/java`，由 `test` 执行；不依赖旧业务的协议／codec／wire 契约测试必须保留在这里，而不是随旧测试层删除。需要注册表的测试用该节点 `Bootstrap.bootStrap()` 与版本化测试垫片。
- Foundation GameTest 在 `src/foundationtest/java`，缺依赖测试在 `src/optionaltest/java`，分别注册到对应源码组的 `resources/fabric.mod.json`；新类未注册不得当作已运行。旧测试层 `src/gametest`／`src/legacytest`、`legacyTest` 与 legacy／optional-legacy 运行已退役，不得恢复。
- Foundation／optional 共用的 GameTest 场景位于 `src/gametestcommon/java` 的 `gametest.common` 包，分别编译进两个 test mod 自身的输出；Foundation／optional run 不得依赖其他测试源集的 class 输出。公共单测夹具位于 `src/testcommon/java`。
- Fabric 服务端 GameTest ID 同时包含类名与方法名；缺依赖过滤统一使用 `syncmaterial-optional-test:optional_*`，不能只按旧类名前缀漏掉新类。`metadata.filters` 必须覆盖全部已注册方法，并以运行日志的实际选择／完成数量验收。
- 真实定时轮询场景必须限制验证查询频率，不能在加速 GameTest 中每 tick 查询数据库而饿死生产导入；bounded 窗口至少覆盖两个生产轮询间隔，不直接调用 ingest／decoder 冒充发现结果。
- 数据库测试通过生产仓储创建 schema；迁移夹具使用明确的历史版本构建方式，不能手写影子 DDL 随意替代当前 schema。
- 本机外置／网络文件系统不直接运行 Gradle；复制受控源码到本地持久目录的独立工程，测试目录在副本 `.runs/<Minecraft>/`，不能跨工作区共用。未提交源码不得只放 `/tmp`；临时产物可重建。
- 本地只保留当前活跃构建副本；只读子代理共用源码，不为每个代理新建工程。并行写入或构建确需隔离时，合并／验收后及时清理临时工作树、`.runs`和构建产物；已交付旧副本不得长期堆积。删除前必须核对独有源码、未推送改动和证据，并获得用户确认。
- CI 每个节点显式跑平台单测、Foundation 服务端与客户端回归、缺可选依赖入口。共享测试仅统计一次；构建成功不能当客户端已测。
- 统一 summary 后才可进入独立的非门禁 `demo-pages` 发布。使用 `--mode suite` 原速记录 1.21.8 Foundation 已注册的完整客户端套件（最终 38 个入口），不按新功能裁剪，不为展示专门编排鼠标操作或拖慢测试。
- 视频角标展示当前中文测试、完成／通过／失败、节点／后端、mod、commit、run 与耗时；保留完整原始 MP4、带标注 MP4 和 GIF 播放入口。历史只保留最近 8 次 run。
- 公开素材仅限离线 Player0／测试世界，不含原始日志、凭据、真实玩家或正式服数据；仅在允许的 push 分支且统一 summary 成功后发布。录制、转码、上传和部署失败不得改变真实测试结论。

## 架构要点

### 客户端/服务端分离

服务端代码**不能依赖** Litematica/MaLiLib（服务端需在没有这些 mod 的情况下启动）。UI 代码从 Litematica 复制并改包名为己用，声明为 `modCompileOnly`；`SyncMaterialClientBootstrap` 在 MaLiLib 缺失时按设计跳过界面、HUD 与选区，只保留无界面启动/连接路径。

### 数据流

```
PlacementsDiscovery（每 1 秒轮询 world/syncmatica/placements.json；主文件缺失时回退 .new）
  → IngestService（2 线程解析池；运行时冻结 interpretationId）读取并校验 .litematic
    → LitematicMaterialDecoder / shared litematic 管线产出材料统计（容器库存由区域扫描另行提供）
      → SqliteProjectStore 持久化到 world/syncmaterial/runtime-v2.sqlite（schema 3）
        → 客户端 MaterialStatsRequestC2SPacket
          → FoundationNetworkAdapter 读取 ProjectSnapshot、团队与进度
            → MaterialStatsResponseS2CPacket、MaterialCatalogUpdateS2CPacket、
              AreaInventorySnapshotS2CPacket、协作/团队/进度包
              → GuiMaterialList / HUD / 线框显示

区域库存：FoundationAreaEvents 只响应已加载区块与服务器 tick
  → MinecraftAreaSnapshotSource 只读现有方块实体，不加载区块
  → AreaScanService 按预算扫描并写容器/区域快照
  → FoundationAreaNetworkAdapter 推送 AreaInventorySnapshotS2CPacket 与仓库线框
```

旧库 `syncmaterial.db` 不参与该数据流：首次打开新库前只把旧主文件及 `-wal`/`-shm` 复制到 `syncmaterial/legacy-backups/`，不导入、不打开、不迁移、不删除原文件。

### 网络包注册时序（关键）

```
SyncMaterial.onInitialize()
  ├─ NetworkPayloadTypes.register()                    ← 必须最先注册，否则客户端崩溃
  ├─ NetworkLifecycle.register(FoundationNetworkAdapter.backend())
  │    ├─ Hello 接收器（全进程一次）＋ 断线清理（全进程一次）
  │    └─ FoundationNetworkAdapter.register()
  │         └─ FoundationAreaNetworkAdapter / FoundationTeamNetworkAdapter /
  │            FoundationProjectViewNetworkAdapter 的业务 receiver
  ├─ SyncmaticaServerContextLifecycle.register()        ← 绑定真实服务器上下文并保留注销句柄
  └─ registerFoundationRuntime()
       ├─ SERVER_STARTING: （新库不存在时）旧库仅复制备份 → 打开 ServerRuntime(runtime-v2.sqlite)
       │    → ServerRuntimeRegistry.install → ProtocolHandshake.registerServer
       │    → attach MinecraftAreaSnapshotSource
       ├─ SERVER_STARTED: startDiscovery(placements/syncmatics) + 重新 attach source
       ├─ END_SERVER_TICK: FoundationAreaEvents.drain() + runtime.tick()
       │                   + FoundationNetworkAdapter.tick()
       │                   + FoundationTeamNetworkAdapter.tick()
       └─ SERVER_STOPPING: 清握手/区域事件 → 关闭 Foundation 适配器 → 关闭 runtime

SyncMaterialClientBootstrap.onInitializeClient()（MaLiLib 缺失时按设计降级返回）
  └─ SyncMaterialClient.onInitializeClient()
       ├─ Configs.loadFromFile + 注册 MaLiLib 配置/keybind/HUD/渲染回调
       ├─ ModNetworkHandlerClient.register()           ← 客户端 S2C receiver
       └─ InventoryWatcher.register() + 会话/项目视图/团队 tick
```

`NetworkPayloadTypes.register()` 必须在 `onInitialize()` 中完成，不能延迟到 `SERVER_STARTING`。Hello 与断线由 `NetworkLifecycle` 全进程只注册一次，业务 receiver 由 Foundation 适配器注册；服务端 receiver 按请求捕获当前 `MinecraftServer` 与连接令牌，异步回调重新核对 `ServerRuntimeRegistry`、连接身份与 generation，不捕获可替换的全局 service。

### 网络包清单

| C2S 包 | 用途 |
|---|---|
| HelloC2SPacket | 版本握手，上报客户端协议版本（**格式永久冻结**） |
| MaterialStatsRequestC2SPacket | 请求材料清单 |
| MaterialListCloseC2SPacket | 材料列表关闭通知 |
| JoinCollaborationC2SPacket | 加入协作（schematicId, materialId, inventoryCounts） |
| LeaveCollaborationC2SPacket | 退出协作 |
| InventoryUpdateC2SPacket | 背包更新上报 |
| QueryMaterialStatusC2SPacket | 查询材料状态 |
| StagingAreaConfigC2SPacket | 备货区／仓库配置（CRUD + 子区域管理） |
| RescanStagingAreaC2SPacket | 手动刷新请求 |
| OwnerActionC2SPacket | 负责人操作（转让/添加副负责人/移除副负责人/自行认领开关） |
| BatchAssignC2SPacket | 批量分配材料给玩家 |
| KickFromMaterialC2SPacket | 按材料踢出玩家 |
| PlayerListRequestC2SPacket | 请求玩家列表 |
| TeamCommandC2SPacket | 项目／请求关联的团队管理动作（协议 4，含 UUID 目标） |
| WarehouseContainerRequestC2SPacket | 旧客户端取货订阅／关闭，请求仓库容器明细 |
| ProjectViewCommandC2SPacket | 项目／全局 scope 视图生命周期与兴趣、协作命令（协议 5） |

| S2C 包 | 用途 |
|---|---|
| HelloS2CPacket | 版本握手回应，含服务端协议版本与是否接受该客户端（**格式永久冻结**） |
| MaterialStatsResponseS2CPacket | 材料清单响应 |
| MaterialCatalogUpdateS2CPacket | Foundation 材料目录原地更新（协议 2） |
| AreaInventorySnapshotS2CPacket | Foundation 权威去重库存与新鲜度（协议 3，绑定目录修订与库存序号） |
| CollaborationStatusS2CPacket | 协作状态（含参与者列表） |
| StagingAreaConfigResponseS2CPacket | 备货区／仓库配置响应（含完整区域列表） |
| RescanStagingAreaResponseS2CPacket | 刷新结果（success + message） |
| OwnerActionResponseS2CPacket | 负责人操作结果 |
| BatchAssignResponseS2CPacket | 批量分配结果 |
| KickFromMaterialResponseS2CPacket | 踢出结果 |
| PlayerListResponseS2CPacket | 玩家列表（名称 + 在线状态） |
| TeamResponseS2CPacket | 关联管理结果／玩家目录及项目团队状态推送（协议 4） |
| WarehouseContainerResponseS2CPacket | 旧客户端取货订阅的仓库容器明细快照 |
| ProjectViewS2CPacket | 项目／全局 scope 视图结果与 typed 权威快照（协议 5） |
| WarehouseAreaResponseS2CPacket | 仓库区域线框（全局广播，含被引用仓库 ID） |

### 协议版本兼容（必读）

客户端与服务端版本可能不一致（服务器不可能要求所有玩家同时更新），因此有以下约束。

**进服流程**：客户端 JOIN 时发 `HelloC2SPacket` 上报协议版本 → 服务端记录并回 `HelloS2CPacket` → 握手通过后才推送备货区与仓库的初始数据。未握手的玩家视为没装本 mod，服务端不给它发任何包。

**四条硬规矩**：

1. **`HelloC2SPacket` / `HelloS2CPacket` 的字段结构永久冻结。** 它们是全部版本协商的地基，自己变了就无法得知对端是谁。要传新信息一律新开包。
2. **已发布的包，字段顺序和类型不要改。** 字节流里没有标签，接收方完全靠顺序去数，插一个字段就会让旧版本从那里开始全部错位 —— 表现为客户端被踢下线且只显示 `Internal Exception`，玩家无法自诊断。要改语义就新开包，老包留着。
3. **协议版本号独立于 mod 版本号。** 只有线格式或语义真变了才 bump `ProtocolVersion.CURRENT`。纯 UI 调整、渲染修复不要动它，无谓 bump 会让旧客户端凭空丢功能。
4. **新增能力必须带版本判断。** 服务端侧 `ProtocolHandshake.supports(player, N)`，客户端侧 `ClientProtocolState.serverSupports(N)`。客户端发现服务端不支持时应置灰按钮并提示，而非静默失败。

**优先靠字段扩展而非新开包。** `StagingAreaConfigC2SPacket` 用一个 `action` 字符串支撑多种操作，加新操作不需要改包结构；但新增 `action` 取值属于**语义变更**，旧服务端的白名单会静默丢弃它，因此仍需 bump 协议版本并加判断。

**服务端比客户端宽容。** 服务端只在旧客户端会真正写坏数据时才抬高 `ProtocolVersion.MIN_COMPATIBLE` 硬性拒绝（应极力避免）；客户端发现服务端旧了则自行减少功能，不阻断游戏。当前 `CURRENT=5`、`MIN_COMPATIBLE=1`、schema 3；协议 1—4 的旧客户端适配保留，历史二进制验证与旧协议缺陷修复延后到稳定版后。

### Mixin 规范

- 每个 Mixin 类只针对**一个目标类**，不能将多个目标放在同一个 `@Mixin(targets = {...})` 中
- Syncmatica 发现监听必须绑定真实服务端上下文并保留注销句柄；不能通过客户端 `LitematicManager.setActiveContext` 选择服务端数据库。事件只用于取 ID，元数据读取 manager 当前 active placement；最终入队前复核实时 context 和所属世界。
- Syncmatica 的客户端断开会清掉同 JVM 全局服务端 context。仍在运行的服务器由自己的 tick 恢复缺失／停止的 context 并重新绑定 consumer，不能替换其他活跃世界，也不能把客户端断开当成服务端停止。

### 关键实现细节

- 收集缺口 = `max(0, countTotal - stagingCount - warehouseCount - allPlayersCount)`；搬运口径见 `ProgressFormulas.pickupMissing`，HUD/GUI 使用同一公式。
- Foundation 区域库存同项目按物理来源去重，备货区优先；重叠提示与未知／过期警告分开。
- Foundation 取货的 `warehouseContents` 库存与 pending reason 按玩家当前维度隔离，旧维度卸载／待扫描不得撤掉当前维度高亮；材料总览仍使用全项目口径，两种判断都保留全局 inventory revision 防旧快照，不能把 unknown 当作 zero/current。
- 项目删除与孤立容器回收在同一 SQLite 事务完成；仅清理由 `area_chunk_containers` 不再引用的容器，其他项目或全局仓库仍在引用的物理库存必须保留。
- Foundation 区域发布以 before/after 快照的 `AreaPublishScope` 分类为准，不按 action 猜测影响范围；staging 只更新所属项目，仓库定义／几何只影响全局视图及旧新引用项目，staging-only 不重复全局仓库广播。几何与引用变化要补既有取货快照，纯改名不补取货；删除项目保留删除广播但不再发新配置，行 revision 单独变化不发布。typed 差异推送细分 staging 与 warehouse-ref 通道，复合变化可各发一次；OPEN／刷新仍全量发送两类配置，不能因差量优化漏掉首次同步。
- Foundation 扫描只读已加载区块的现有方块实体；不初始化待加载实体，不展开 loot；卸载不等于拆箱。
- 区域扫描批次架构、协议与验收见 `docs/rewrite/area-scanning.md`。
- `StagingAreaSelector` 使用 `isPressed()` 而非 `wasPressed()` 检测鼠标点击（避免被游戏输入系统消耗）。
- 协议 5 仓库视图按界面实例持有租约：名称弹窗／子编辑器的父链及准星选区的返回界面仍在使用原视图。选区 active 时，即使背包等其他界面暂时可见，精确 `returnScreen` 仍保留租约；当前可见界面与选区返回路径必须同时核对。会话在客户端 tick 释放不再位于任何有效返回路径的租约，不能把 `removed()` 一律视为退出，也不能把已替换界面的租约留到断线。区域行的左 Shift 删除使用原版 `InputConstants.isKeyDown`。
- 区域配置回调与仓库界面租约由连接级 `ClientScreenBindings` 统一回收；断线后不能重新注册或回放旧 store，listener 在回调内关闭时本批后续 action 不再投递。
- 协议 5 取货以 `WAREHOUSE` 的既有 `success` 区分可用与不可用完成边界；`success=false + COMPLETE` 表示撤销当前高亮，不表示已知空仓库。旧接收逻辑按空快照撤高亮，新逻辑保留材料页最近观测并等待新鲜快照；恢复使用同项目视图刷新，成功、关闭取货、换项目、换维度及断线取消旧重试，不新增线格式或协议枚举。
- HUD 颜色使用 ARGB 格式（`0xFFFFFFFF` 完全不透明白色）。
- 所有 Foundation 服务端 C2S handler 在副作用前校验玩家、项目与材料归属及包内配额；异步结果重新核对当前 runtime、连接 generation 与玩家身份，不按旧回调写入或广播。
- `PlacementsDiscovery` 串行扫描 `placements.json`，`IngestService` 用冻结的 interpretationId 与最新 announced hash 判定新鲜度；解析结果经单 writer 事务提交，关闭、新意图或同 ID 换 hash 后旧结果不得覆盖新状态。
- `ServerRuntime` 拥有解析／发现执行器、存储、区域扫描、协作、进度与团队服务；`ServerRuntimeRegistry` 按 `MinecraftServer` 安装和关闭。STOPPING 先封闭入口，再按有界顺序关闭适配器与 runtime；部分构造失败必须回收已创建资源。
- Foundation 团队权限与材料写入同 writer 事务；分配不生成背包量，踢人清持久／在线观测；身份与目标解析不依赖截断的可见目录。详见 `docs/rewrite/team-management.md`。
- 管理回包按项目／请求／连接代次／原界面匹配；`requestId=0` 的团队状态推送不重开 GUI、不重置材料目录／区域快照。旧匿名响应不得跨订阅扇出。
- 旧客户端（协议 1—4）的取货按玩家所有已订阅项目的仓库 ID 并集推送；引用增删只刷新已有项目条目并主动推送当前并集，最后一个引用移除也必须发空快照；不得给无关项目创建订阅或要求玩家重开取货。
- 旧客户端取货在引用集合变化后，只让相关旧订阅者经现有连接／generation 围栏重建快照；普通区域编辑不额外推送，同一玩家一次合并投递。线框订阅与取货订阅是不同职责，不能混为同一集合。
- 旧客户端材料清单失败时只发真实系统聊天，不发伪造的空成功清单、不订阅；旧取货在同一读事务区分项目缺失与存在但无容器，缺失项目不得污染其他有效并集，暂态故障不退订。删除同时清理仅取货订阅，迟到的异步结果不得越过连接／generation 清掉新订阅。
- 旧取货与线框投影由 `FoundationNetworkAdapter` 的连接／订阅跟踪与 `FoundationAreaNetworkAdapter` 的区域投影共同处理：订阅初始即使为空也发包；脏扫描推送跳过空并集；引用刷新只更新既有项目且最后引用移除必须发空快照。旧包与协议 5 的引用增删共用这些组件，现代客户端仍忽略旧包。删除项目时先清 staging 缓存，再在订阅仍存在时推送删除后的并集（含空快照），随后才移除项目；仓库定义未变时仅向删除前订阅者刷新引用，不做全员区域重播，最后发送删除通知。
- 批量分配、踢人与团队操作在副作用前校验材料／项目归属，外来材料 ID 整包拒绝；离开与幂等操作按事务结果清理内存，不重复副作用。
- 编辑器坐标意图在失效丢弃时通过 `UpdateDebouncer` 回调清目标字段，正常发送则保留到 SAVED/IDLE，兼顾失效恢复与 SAVING 窗口；旧协议世界侧只重建当前项目线框，删除与空 areas 清理例外。
- 单活跃项目下查看不等于切换：协议 5 用独立 preview 视图保留活动项目租约，旧协议预览不发送 LIST；预览只读，只有 Syncmatica 行内按钮或材料清单底部“设为当前项目”才提升。提升复用原子切换并全量重同步背包、取货及 AREA_CONFIG；关闭预览只退订预览项目，迟到回包不得顶掉新意图。激活时用权威个人观测初始化背包 diff，零观测不生成零包，消失材料补 0 且零键移除避免重复；预览团队状态只缓存，提升后应用；旧协议取货显式迁移订阅，活动项目删除也退订。
- 直接 editor／project 切换不转移旧材料 GUI，但后台 pickup 本地状态必须与恢复的 `WAREHOUSE_CONTENTS` 兴趣一致；不支持协议 5 的旧连接成对关闭旧材料／取货订阅并按偏好恢复新项目，现代协议下迟到旧响应不得另建旧取货订阅。
- `HiddenWarehouses` 多人键沿用 `serverInfo.ip`，单人键使用 `singleplayer:<存档文件夹名>`，只取目录名不写绝对路径；旧 `singleplayer#ID` 无法判定存档归属，加载时丢弃并恢复可见，不能继续跨存档误隐藏。
- HUD 标题始终使用活动项目名并按窗口截断；预览页底栏标明当前项目，Syncmatica 当前行仅显示不可点击的“当前项目”标记，非当前行才提供显式提升，不能用展示变化替代切换。
- 服务端每连接最多保留 8 个不同项目／全局 scope 视图；`ProjectViewLimits` 同时限制单包 1 MiB、进度总载荷 16 MiB 与并发装配数。同 scope 刷新与 close 不受上限影响；Foundation 对拒绝的 OPEN／SET_INTERESTS 明确回错，零 mask 缺项目必须删除视图，不能静默遗留空订阅。
- 缺失原理图等待与正常材料订阅分离：每连接最多等待 8 份、30 秒，重复查询刷新；出现即转正并发送真实材料数据，到期先复查，超限、超时、关闭与断线清理。等待包含连接代次，opening 被取消后不得阻塞后续投递；`FoundationDeliveryTracker` 的项目 fence 与 token 使用 60 秒有效期，过期自动清理；opening 阻塞的查询保存原始 token 并在解除后重试，close/delete 后旧 token 不得复活。等待超时／超限不得删除其他正常订阅，读取失败与不存在分开。
- `PlacementsDiscovery` 首轮先用真实持久项目初始化 `committed`，只有存在且完整可信的主文件／`.new` 才允许删除缺项；文件缺失、坏 JSON、坏行、重复 ID、歧义或初始化读取失败不得删除，下轮重试。真实 Syncmatica 项目必须经 manager 注册，不能只写 JSON 冒充有效夹具。
- 直接 editor 跨项目切换通过 `PendingProjectSwitch.editor` 显式携带意图，OPENED 后才落到本地租约；同 scope ERROR／身份不匹配／装配失败／重试到期须恢复仍存活的 live editor，不能只在 OPEN mask 添加 AREA_CONFIG。
- 同一项目 ID 换 hash 重导入时，`IngestService` 以最新 announced hash 判定材料新鲜度，旧异步解析结果不得覆盖新状态；区域发布按 `AreaPublishScope` 重算引用变化，不得沿用旧引用给无关项目创建订阅。
- schema 迁移只有在提交成功或回滚成功后才恢复 autoCommit；回滚失败保留原迁移异常与回滚异常，由外层关闭连接，不得因恢复 autoCommit 而提交半迁移。`ServerRuntime` 任一组件构造失败都要清理已创建执行器／服务／数据库；只有 attach 已尝试才关闭 hook，部分构造不得跳过 store，关闭异常不改变租约恢复边界。
- `CommittedStorageException` 只表示具体写操作已持久化、连接收尾失败，不得按未提交失败回滚或重放；前置读取的异常不能冒充写入成功。Foundation 摄取按预期写操作传播已提交结果并告警，连接保持 fail-closed。首次导入失败的项目从完整清单消失时必须撤销 retry；删除失败必须保留 failedRemovals 参与后续对账，二者都不能永久阻塞故障恢复。
- 直接重构必须以查明的职责纠缠和可验证回归为依据，不是再次全仓重写。保持协议 5／最低兼容 1、schema 3、默认 Foundation、旧库隔离、连接代次及服务器关闭生命周期。
- WP10 旧业务退场已在 beta.20 完成：生产与测试层只保留 Foundation 单后端，旧运行已删除；协议 5 冻结包格式、握手、能力门与必要旧包适配继续保留。真实取货测试必须使用生产 `togglePickupMode()`，`ProjectViewClient.setPickup` 只控制兴趣，不能冒充玩家开启高亮。快速状态转换可用连接级、可注销的只读观察者验证，不能替换生产 receiver 或依赖慢扫描。旧协议上下兼容与旧客户端历史验证在稳定版后从稳定基线重建；全部任务完成前不发布。

### 数据库表

SQLite（`SqliteProjectStore`，AutoCloseable；`world/syncmaterial/runtime-v2.sqlite`，schema 3）：
`players`, `projects`, `materials`, `material_claims`, `player_inventories`, `project_deputies`,
`areas`, `warehouse_refs`, `store_state`, `containers`, `container_items`, `container_tombstones`,
`area_chunks`, `chunk_generations`, `area_chunk_containers`

旧 `syncmaterial.db` 不导入、不打开、不迁移、不删除：只在首次打开新库前把主文件及 `-wal`/`-shm` 复制到 `syncmaterial/legacy-backups/`，保留原文件与备份。

## 核心模块

- **SyncMaterial** — 服务端组合根：注册 payload、Foundation 网络后端、Syncmatica 生命周期与 Foundation runtime 事件。
- **ServerRuntime / ServerRuntimeRegistry** — 每服务器 runtime：解析/发现执行器、SQLite 存储、区域扫描、协作、进度、团队、订阅与视图状态；Registry 负责安装和关闭。
- **FoundationNetworkAdapter** — 材料清单、协作、背包快照、查询/关闭与进度推送；连接 generation、opening fence 与旧取货订阅跟踪。
- **FoundationAreaNetworkAdapter** — 备货区/仓库 CRUD、区域配置与快照、手动刷新、旧客户端取货与线框投影。
- **FoundationTeamNetworkAdapter** — 负责人操作、团队命令、批量分配、按材料踢人与玩家目录。
- **FoundationProjectViewNetworkAdapter** — 协议 5 项目/全局 scope 视图、兴趣、差异推送与协作命令。
- **PlacementsDiscovery / IngestService / LitematicMaterialDecoder** — placements 轮询、真实 Syncmatica 校验、litematic 解析、材料入库与新鲜度判定。
- **AreaScanService / MinecraftAreaSnapshotSource / FoundationAreaEvents** — 已加载区块只读扫描、容器/区域快照与变更发布。
- **SqliteProjectStore 及仓储** — schema 3、玩家/项目/材料/认领/库存/团队/区域/容器/仓库引用事务；新库路径固定，旧库只备份。
- **SyncMaterialClientBootstrap / SyncMaterialClient** — 客户端入口、MaLiLib 缺失降级、配置/键位/HUD/渲染/背包与网络 receiver 接线。
- **Configs** — 通用/HUD/渲染三标签页与 `HiddenWarehouses` 持久化；颜色使用 ARGB。
- **GuiMaterialList / GuiStagingAreaEditorNormal / GuiStagingAreaEditorSubRegion / GuiWarehouseManager / GuiWarehouseEditor / GuiWarehouseRefPopup** — 材料页、备货区/子区域编辑、仓库管理与引用弹窗。
- **StagingAreaSelector / StagingAreaRenderer** — 准星选区与区域/仓库线框渲染（MaLiLib IRenderer）。
- **InventoryWatcher / InventoryScanner / OnlineInventoryTracker** — 客户端背包/潜影盒观测与服务端在线背包新鲜度跟踪。
- **ClientSessionManager / ClientProjectCoordinator / ProjectViewClient / TeamManagementClient** — 连接代次、项目协调、协议 5 视图租约与团队/编辑回包匹配。

## 当前开发阶段

WP10 旧业务退场已完成（beta.20）：生产只保留 Foundation 单后端并默认启用；旧库原文件不导入、不覆盖、不删除；历史协议兼容与正式发布延后到稳定版后。完整重构状态、已交付批次与验收记录以 [`docs/rewrite/progress.md`](docs/rewrite/progress.md) 为准；本节只维护当前有效边界，不把批次完成等同于重构全部完成。

- **已退役**: 旧业务生产实现（旧存储实现、协作、备货区管理、旧解析／统计引擎）、旧测试层、旧单测任务与双后端／缺依赖旧运行；不得恢复或新增第二套业务存储。
- **当前能力**: Foundation 材料统计与撮合、协作／进度、备货区与仓库 CRUD、区域扫描、团队与批量协作、协议 5 项目／全局视图、旧包取货与线框兼容适配、MaLiLib 客户端界面与 HUD。
- **后续验收**: 以三节点完整矩阵、统一 summary 与 CI 结果为准；全部任务完成前不 tag／release，正式服切换另行批准。

## 代码规范

- **提交信息使用中文**
- 修改代码时更新根 `gradle.properties` 的唯一 `mod_version`，节点版本由构建派生
- `README.md` 中不维护手写 mod 版本号
- 发行版本保持 `<Minecraft>-<mod_version>`，不能在各节点分别硬编码 mod 版本

## 工作流约定

**每次改完代码，验证通过后自行提交并推送，无需等待确认。**

顺序固定为：

1. 跑 `./gradlew buildAllVersions checkAllVersions testAllClients testOptionalDependencies` —— 三节点单测、GameTest、客户端和缺依赖启动全部通过；静态告警按共享／平台基线核对，不增加未经批准的新告警，不能将三节点数量直接相加与单版本 28 条比较
2. 扫调试残留（`System.out` / `printStackTrace` / `TODO` / `FIXME`）
3. 核对根 `gradle.properties` 的 `mod_version` 与各节点产物版本
4. 中文提交信息，说明改了什么、为什么这么改
5. `git push` 到当前分支，并确认 CI 结果

验证不通过就不要提交，先修好。发布（打 tag）仍需明确指示，不在此约定内。

## 发布流程

> 当前决策（2026-12-16）：正式发布延后。全部任务完成前不 tag、不 release、不切正式服；首个稳定版发布后，以该稳定版协议作为新的协议 1 基线，再开展历史兼容与旧客户端验证。当前保留协议 5、最低兼容 1 与必要的旧包适配，不主动拒绝旧连接，也不为旧协议缺陷新增修复。

1. 更新根 `gradle.properties` 版本号 → 完成三节点验证 → 提交
2. 编写 `.github/release-notes/latest.md`（中文，面向玩家） → 提交
3. 打 tag：`git tag v<版本号>`（如 `v1.21.7-0.2.0-alpha.1`）
4. 推送 tag：`git push origin v<版本号>` → GitHub Actions 自动构建发布
5. 发布完成后删除 `.github/release-notes/latest.md` → 提交

## 参考资源

- Litematica 源码: `.关于本项目的依赖模组的源代码/litematica-LTS-1.21.8/`
- MaLiLib 源码: `.关于本项目的依赖模组的源代码/malilib-LTS-1.21.8/`
- Syncmatica 源码: `.关于本项目的依赖模组的源代码/syncmatica-LTS-1.21.8/`
- Wurst 源码: `.关于本项目的依赖模组的源代码/Wurst7-1.21.8/`（ExcavatorHack 选区逻辑参考）
