# AGENTS.md

This file provides guidance to Codex (Codex.ai/code) when working with code in this repository.

## 项目概述

**SyncMaterial** — Litematica/Syncmatica 的增强模组，为服务器共享原理图提供材料统计和团队协作收集功能。

- **平台**: Fabric（Minecraft 1.21.7、1.21.8、26.2，同一开发线）
- **Java**: 构建 JVM 25；共享模块及 1.21.x 编译目标 21，26.2 目标 25
- **构建**: Gradle 9.8.2 + Fabric Loom 1.19.4 + Stonecutter 0.10
- **版本依赖**: 见 `versions/<Minecraft>/gradle.properties`，不能用 26.2 构件替代 1.21.x 构件
- **共享依赖**: SQLite JDBC 3.45.1.0；业务模块位于 `shared/`，禁止 Minecraft/Fabric/可选模组依赖

多版本源码、detached 构建与测试矩阵见 [`docs/rewrite/multiversion.md`](docs/rewrite/multiversion.md)。旧 LTS 分支仅作历史参考，新功能和修复不再人工跨版本分支移植。

完整重构的进度、有效决策、下一批边界与验收记录统一维护在 [`docs/rewrite/progress.md`](docs/rewrite/progress.md)。开始新批次、确认重要决策、完成验收或提交／推送／CI 后同步更新；建议、待决策与已实现事实分开，不能把批次完成当成完整重构完成。

## 构建命令

```bash
JAVA_HOME=<Java25> ./gradlew buildAllVersions        # 三节点发行 jar
JAVA_HOME=<Java25> ./gradlew checkAllVersions        # 共享纯测 + 平台/服务端回归
JAVA_HOME=<Java25> ./gradlew testAllClients          # 三运行时客户端回归
JAVA_HOME=<Java25> ./gradlew testOptionalDependencies # 缺可选依赖的双后端启动验证
JAVA_HOME=<Java25> ./gradlew :26.2:runClient          # 单节点客户端调试
JAVA_HOME=<Java25> ./gradlew :1.21.8:runServer        # 单节点专服调试
```

产物位于 `versions/<Minecraft>/build/libs/SyncMaterial-<Minecraft>-<mod_version>.jar`。

## 测试

```bash
./gradlew :shared:test                              # 无 Minecraft 的纯业务测试
./gradlew :26.2:test :26.2:legacyTest                 # 公共／Foundation + legacy 平台单测
./gradlew :26.2:runGameTest                          # 旧后端 GameTest
./gradlew :26.2:runFoundationGameTest                 # 独立新后端 GameTest
./gradlew :26.2:runClientGameTest :26.2:runFoundationClientGameTest
```

- 纯业务测试在 `shared/src/test/java`，不得加载 Minecraft/Fabric；公共／Foundation 平台单测在根 `src/test/java`，legacy 专属单测在 `src/legacytest/java`，分别由 `test`／`legacyTest` 执行。需要注册表的测试用该节点 `Bootstrap.bootStrap()` 与版本化测试垫片。
- 旧后端 GameTest 在 `src/gametest/java`，Foundation 在 `src/foundationtest/java`，缺依赖测试在 `src/optionaltest/java`，分别注册到对应源码组的 `resources/fabric.mod.json`；新类未注册不得当作已运行。
- 双后端公共 GameTest 场景位于 `src/gametestcommon/java` 的 `gametest.common` 包，按 legacy／Foundation／optional 各自 test mod 输出复用；Foundation／optional run 不得依赖 `gametestClasses` 或其 class 输出。公共单测夹具位于 `src/testcommon/java`，legacy 专属单测位于 `src/legacytest/java` 并由独立 `legacyTest` 任务执行，合并计数时不得遗漏或重复。
- Fabric 服务端 GameTest ID 同时包含类名与方法名；缺依赖过滤统一使用 `syncmaterial-optional-test:optional_*`，不能只按旧类名前缀漏掉新类。`metadata.filters` 必须覆盖全部已注册方法，并以运行日志的实际选择／完成数量验收。
- 真实定时轮询场景必须限制验证查询频率，不能在加速 GameTest 中每 tick 查询数据库而饿死生产导入；bounded 窗口至少覆盖两个生产轮询间隔，不直接调用 ingest／decoder 冒充发现结果。
- 数据库测试通过生产仓储创建 schema；迁移夹具使用明确的历史版本构建方式，不能手写影子 DDL 随意替代当前 schema。
- 本机外置／网络文件系统不直接运行 Gradle；复制受控源码到本地持久目录的独立工程，测试目录在副本 `.runs/<Minecraft>/`，不能跨工作区共用。未提交源码不得只放 `/tmp`；临时产物可重建。
- 本地只保留当前活跃构建副本；只读子代理共用源码，不为每个代理新建工程。并行写入或构建确需隔离时，合并／验收后及时清理临时工作树、`.runs`和构建产物；已交付旧副本不得长期堆积。删除前必须核对独有源码、未推送改动和证据，并获得用户确认。
- CI 每个节点显式跑平台单测、旧后端／Foundation 服务端与客户端回归。共享测试仅统计一次；构建成功不能当客户端已测。
- 统一 summary 后才可进入独立的非门禁 `demo-pages` 发布。使用 `--mode suite` 原速记录 1.21.8 legacy 已注册的完整客户端套件，不按新功能裁剪，不为展示专门编排鼠标操作或拖慢测试。
- 视频角标展示当前中文测试、完成／通过／失败、节点／后端、mod、commit、run 与耗时；保留完整原始 MP4、带标注 MP4 和 GIF 播放入口。历史只保留最近 8 次 run。
- 公开素材仅限离线 Player0／测试世界，不含原始日志、凭据、真实玩家或正式服数据；仅在允许的 push 分支且统一 summary 成功后发布。录制、转码、上传和部署失败不得改变真实测试结论。

## 架构要点

### 客户端/服务端分离

服务端代码**不能依赖** Litematica/MaLiLib（服务端需在没有这些 mod 的情况下启动）。UI 代码从 Litematica 复制并改包名为己用，声明为 `modCompileOnly`。

### 数据流

```
SchematicFolderWatcher 监控 placements.json
  → LitematicaParser 解析 .litematic 文件
    → 存入 SQLite (schematics + material_entries 表)
      → 客户端发 MaterialStatsRequestC2SPacket
        → 服务端查库返回 MaterialStatsResponseS2CPacket
          → GuiMaterialList 独立 UI 显示
```

### 网络包注册时序（关键）

```
ModInitializer.onInitialize()
  ├─ NetworkPayloadTypes.register()               ← 必须最先注册，否则客户端崩溃
  └─ NetworkLifecycle.register()                  ← 共享握手／断线全进程只注册一次
      └─ LegacyNetworkAdapter.register() / FoundationNetworkAdapter.register()

SyncMaterialClient.onInitializeClient()
  └─ ModNetworkHandlerClient.register()          ← 注册客户端 receiver

ServerLifecycleEvents.SERVER_STARTING
  └─ 安装该 MinecraftServer 的 legacy context / Foundation runtime
```

PayloadType 注册必须在 `onInitialize()` 中完成，不能延迟到 `SERVER_STARTING`。公共握手与断线由 `NetworkLifecycle` 编排，legacy 业务 receiver 由 `LegacyNetworkAdapter` 装配；服务端 receiver 不捕获可替换的全局 service，按请求的服务器捕获原上下文，排队后复核上下文及连接身份。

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
| StagingAreaConfigC2SPacket | 备货区配置（CRUD + 子区域管理） |
| RescanStagingAreaC2SPacket | 手动刷新请求 |
| OwnerActionC2SPacket | 负责人操作（转让/添加副负责人/移除副负责人/自行认领开关） |
| BatchAssignC2SPacket | 批量分配材料给玩家 |
| KickFromMaterialC2SPacket | 按材料踢出玩家 |
| PlayerListRequestC2SPacket | 请求玩家列表 |
| TeamCommandC2SPacket | 项目／请求关联的团队管理动作（协议 4，含 UUID 目标） |
| WarehouseContainerRequestC2SPacket | 旧取货订阅／关闭，请求仓库容器明细 |
| ProjectViewCommandC2SPacket | 项目／全局 scope 视图生命周期与兴趣、协作命令（协议 5） |

| S2C 包 | 用途 |
|---|---|
| HelloS2CPacket | 版本握手回应，含服务端协议版本与是否接受该客户端（**格式永久冻结**） |
| MaterialStatsResponseS2CPacket | 材料清单响应 |
| MaterialCatalogUpdateS2CPacket | Foundation 材料目录原地更新（协议 2） |
| AreaInventorySnapshotS2CPacket | Foundation 权威去重库存与新鲜度（协议 3，绑定目录修订与库存序号） |
| CollaborationStatusS2CPacket | 协作状态（含参与者列表） |
| StagingAreaConfigResponseS2CPacket | 备货区配置响应（含完整区域列表） |
| RescanStagingAreaResponseS2CPacket | 刷新结果（success + message） |
| OwnerActionResponseS2CPacket | 负责人操作结果 |
| BatchAssignResponseS2CPacket | 批量分配结果 |
| KickFromMaterialResponseS2CPacket | 踢出结果 |
| PlayerListResponseS2CPacket | 玩家列表（名称 + 在线状态） |
| TeamResponseS2CPacket | 关联管理结果／玩家目录及项目团队状态推送（协议 4） |
| WarehouseContainerResponseS2CPacket | 旧取货订阅的仓库容器明细快照 |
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

**优先靠字段扩展而非新开包。** `StagingAreaConfigC2SPacket` 用一个 `action` 字符串支撑了 13 种操作，加第 14 种不需要改包结构 —— 这是控制包数量膨胀的主要手段。但注意：加 `action` 新取值属于**语义变更**，旧服务端的白名单会静默丢弃它，因此仍需 bump 协议版本并加判断。

**服务端比客户端宽容。** 服务端只在旧客户端会真正写坏数据时才抬高 `ProtocolVersion.MIN_COMPATIBLE` 硬性拒绝（应极力避免）；客户端发现服务端旧了则自行减少功能，不阻断游戏。

### Mixin 规范

- 每个 Mixin 类只针对**一个目标类**，不能将多个目标放在同一个 `@Mixin(targets = {...})` 中
- Syncmatica 发现监听必须绑定真实服务端上下文并保留注销句柄；不能通过客户端 `LitematicManager.setActiveContext` 选择服务端数据库。事件只用于取 ID，元数据读取 manager 当前 active placement；最终入队前复核实时 context 和所属世界。
- Syncmatica 的客户端断开会清掉同 JVM 全局服务端 context。仍在运行的服务器由自己的 tick 恢复缺失／停止的 context 并重新绑定 consumer，不能替换其他活跃世界，也不能把客户端断开当成服务端停止。

### 关键实现细节

- 收集缺口 = `max(0, countTotal - stagingCount - warehouseCount - allPlayersCount)`；搬运口径见 `ProgressFormulas.pickupMissing`，HUD/GUI 使用同一公式
- Foundation 区域库存同项目按物理来源去重，备货区优先；重叠提示与未知／过期警告分开
- Foundation 取货的 `warehouseContents` 库存与 pending reason 按玩家当前维度隔离，旧维度卸载／待扫描不得撤掉当前维度高亮；材料总览仍使用全项目口径，两种判断都保留全局 inventory revision 防旧快照，不能把 unknown 当作 zero/current。
- 项目删除与孤立容器回收在同一 SQLite 事务完成；仅清理由 `area_chunk_containers` 不再引用的容器，其他项目或全局仓库仍在引用的物理库存必须保留。
- Foundation 区域发布以 before/after 快照的 `AreaPublishScope` 分类为准，不按 action 猜测影响范围；staging 只更新所属项目，仓库定义／几何只影响全局视图及旧新引用项目，staging-only 不重复全局仓库广播。几何与引用变化要补既有取货快照，纯改名不补取货；删除项目保留删除广播但不再发新配置，行 revision 单独变化不发布。typed 差异推送细分 staging 与 warehouse-ref 通道，复合变化可各发一次；OPEN／刷新仍全量发送两类配置，不能因差量优化漏掉首次同步。
- Foundation 扫描只读已加载区块的现有方块实体；不初始化待加载实体，不展开 loot；卸载不等于拆箱
- 区域扫描批次架构、协议与验收见 `docs/rewrite/area-scanning.md`
- `StagingAreaSelector` 使用 `isPressed()` 而非 `wasPressed()` 检测鼠标点击（避免被游戏输入系统消耗）
- 协议 5 仓库视图按界面实例持有租约：名称弹窗／子编辑器的父链及准星选区的返回界面仍在使用原视图。选区 active 时，即使背包等其他界面暂时可见，精确 `returnScreen` 仍保留租约；当前可见界面与选区返回路径必须同时核对。会话在客户端 tick 释放不再位于任何有效返回路径的租约，不能把 `removed()` 一律视为退出，也不能把已替换界面的租约留到断线。区域行的左 Shift 删除使用原版 `InputConstants.isKeyDown`。
- 区域配置回调与仓库界面租约由连接级 `ClientScreenBindings` 统一回收；断线后不能重新注册或回放旧 store，listener 在回调内关闭时本批后续 action 不再投递。
- 协议 5 取货以 `WAREHOUSE` 的既有 `success` 区分可用与不可用完成边界；`success=false + COMPLETE` 表示撤销当前高亮，不表示已知空仓库。旧接收逻辑按空快照撤高亮，新逻辑保留材料页最近观测并等待新鲜快照；恢复使用同项目视图刷新，成功、关闭取货、换项目、换维度及断线取消旧重试，不新增线格式或协议枚举。
- HUD 颜色使用 ARGB 格式（`0xFFFFFFFF` 完全不透明白色）
- `ModNetworkHandler` 所有 C2S handler 都有输入验证
- `SchematicFolderWatcher.scanOnce()` 用扫描准入防止并发重入；解析完成经 owner 的串行摄取事务提交，关闭／新意图后拒绝旧结果。
- legacy 资源、订阅与时钟任务由 `LegacyServerContext` 拥有；STOPPING 先封闭，STOPPED 有界回收并最后关库，详见 `docs/rewrite/legacy-lifecycle.md`。
- Foundation 团队权限与材料写入同 writer 事务；分配不生成背包量，踢人清持久／在线观测；身份与目标解析不依赖截断的可见目录。详见 `docs/rewrite/team-management.md`。
- 管理回包按项目／请求／连接代次／原界面匹配；`requestId=0` 的团队状态推送不重开 GUI、不重置材料目录／区域快照。旧匿名响应不得跨订阅扇出。
- 协议 1—4 取货按玩家所有已订阅项目的仓库 ID 并集推送。legacy 引用增删只刷新已有项目条目并主动推送当前并集，最后一个引用移除也必须发空快照；不得给无关项目创建订阅或要求玩家重开取货。
- Foundation 旧取货在引用集合变化后，只让相关旧订阅者经现有连接／generation 围栏重建快照；普通区域编辑不额外推送，同一玩家一次合并投递。线框订阅与取货订阅是不同职责，不能混为同一集合。
- Foundation 旧材料清单失败时只发真实系统聊天，不发伪造的空成功清单、不订阅；旧取货在同一读事务区分项目缺失与存在但无容器，缺失项目不得污染其他有效并集，暂态故障不退订。删除同时清理仅取货订阅，迟到的异步结果不得越过连接／generation 清掉新订阅。
- `LegacyWarehouseNetworkAdapter` 由 `LegacyServerContext` 持有，统一旧取货与线框投影：订阅初始即使为空也发包；脏扫描推送跳过空并集；引用刷新只更新既有项目且最后引用移除必须发空快照。旧包与协议 5 的引用增删共用该组件，现代客户端仍忽略旧包；业务层不得再反向调用 `ModNetworkHandler` 的重复投影实现。删除项目时先清 staging 缓存，再在订阅仍存在时 `refreshProjectReferences` 推送删除后的并集（含空快照），随后才 `forgetProject`；仓库定义未变时仅向删除前材料订阅者刷新 referencedIds，不做全员区域重播，最后发送删除通知。不得用会跳过空并集且重复无关项目的普通脏推送替代。
- legacy 的 Join／Leave／批量分配／Kick 在副作用前校验材料 ID 归属，外来 ID 整包拒绝；`SchematicDatabase.executeUpdate` 返回受影响行数，退出只在实际删除命中时清内存，正常幂等操作不变。
- 编辑器坐标意图在失效丢弃时通过 `UpdateDebouncer` 回调清目标字段，正常发送则保留到 SAVED/IDLE，兼顾失效恢复与 SAVING 窗口；旧协议世界侧只重建当前项目线框，删除与空 areas 清理例外。
- 单活跃项目下查看不等于切换：协议 5 用独立 preview 视图保留活动项目租约，旧协议预览不发送 LIST；预览只读，只有 Syncmatica 行内按钮或材料清单底部“设为当前项目”才提升。提升复用原子切换并全量重同步背包、取货及 AREA_CONFIG；关闭预览只退订预览项目，迟到回包不得顶掉新意图。激活时用权威个人观测初始化背包 diff，零观测不生成零包，消失材料补 0 且零键移除避免重复；预览团队状态只缓存，提升后应用；旧协议取货显式迁移订阅，活动项目删除也退订。
- 直接 editor／project 切换不转移旧材料 GUI，但后台 pickup 本地状态必须与恢复的 `WAREHOUSE_CONTENTS` 兴趣一致；legacy 直接替换成对关闭旧材料／取货订阅并按偏好恢复新项目，现代协议下迟到旧响应不得另建旧取货订阅。
- `HiddenWarehouses` 多人键沿用 `serverInfo.ip`，单人键使用 `singleplayer:<存档文件夹名>`，只取目录名不写绝对路径；旧 `singleplayer#ID` 无法判定存档归属，加载时丢弃并恢复可见，不能继续跨存档误隐藏。
- HUD 标题始终使用活动项目名并按窗口截断；预览页底栏标明当前项目，Syncmatica 当前行仅显示不可点击的“当前项目”标记，非当前行才提供显式提升，不能用展示变化替代切换。
- 服务端每连接最多保留 8 个不同项目／全局 scope 视图，同 scope 刷新与 close 不受上限影响；Foundation 对拒绝的 OPEN／SET_INTERESTS 明确回错，零 mask 缺项目必须删除视图，不能静默遗留空订阅。
- 缺失原理图等待与正常材料订阅分离：每连接最多等待8份、30秒，重复查询刷新；出现即转正并发送真实材料数据，到期先复查，超限、超时、关闭与断线清理。等待包含连接代次，opening 被取消后不得阻塞后续投递；fence与token使用60秒有效期，过期自动清理，不设永久项目数量上限；opening阻塞的查询保存原始token并在解除后重试，close/delete后旧token不得复活。等待超时／超限不得删除其他正常订阅，读取失败与不存在分开。
- Foundation placements 首轮先用真实持久项目初始化 `committed`，只有存在且完整可信的主文件／`.new`才允许删除缺项；文件缺失、坏JSON、坏行、重复ID、歧义或初始化读取失败不得删除，下轮重试。真实 Syncmatica 项目必须经 manager 注册，不能只写JSON冒充有效夹具。
- 直接 editor 跨项目切换通过 `PendingProjectSwitch.editor` 显式携带意图，OPENED后才落到本地租约；同scope ERROR／身份不匹配／装配失败／重试到期须恢复仍存活的live editor，不能只在OPEN mask添加AREA_CONFIG。
- legacy 改hash重导入使用严格引用读取刷新既有取货订阅，读取失败保留旧订阅但其他材料／线框发布继续；`publishContainersExcluding`只给不持有该项目订阅的玩家补共享内容，避免同一玩家重复并集。
- schema 迁移只有在提交成功或回滚成功后才恢复autoCommit；回滚失败保留原迁移异常与回滚异常，由外层关闭连接，不得因恢复autoCommit而提交半迁移。`ServerRuntime` 任一组件构造失败都要清理已创建执行器／服务／数据库；只有attach已尝试才关闭hook，部分构造不得跳过store，关闭异常不改变租约恢复边界。
- `CommittedStorageException` 与 legacy `TransactionCommittedException` 只表示具体写操作已持久化、连接收尾失败，不得按未提交失败回滚或重放；前置读取的异常不能冒充写入成功。Foundation 摄取按预期写操作传播已提交结果并告警，legacy 从事务结果恢复已删材料 ID 后清派生缓存，连接均保持 fail-closed。首次导入失败的项目从完整清单消失时必须撤销 retry；删除失败必须保留 failedRemovals 参与后续对账，二者都不能永久阻塞故障恢复。
- 直接重构必须以查明的职责纠缠和可验证回归为依据，不是再次全仓重写。保持协议 5／最低兼容 1、schema 3、默认 legacy、旧库隔离、连接代次及服务器关闭生命周期；WP9 收尾不能自动视为 WP10 已获删除或切换授权。
- WP10 前置逐职责审计见 `docs/rewrite/progress.md` 4P及后续复核：beta.7—beta.15已补导入、世界监听、区域GUI、真实断线重开、取货新鲜度、跨维度、删除、直接编辑器意图与异常资源清理等证据；WP9维护和本轮补证的状态以进度文档为准，不据此宣称WP10已放行。真实取货测试必须使用生产 `togglePickupMode()`，`ProjectViewClient.setPickup` 只控制兴趣，不能冒充玩家开启高亮。快速状态转换可用连接级、可注销的只读观察者验证，不能替换生产receiver或依赖慢扫描。旧协议上下兼容与旧客户端验证均在稳定版后从稳定基线开展。

### 数据库表

SQLite（`SchematicDatabase.java`，AutoCloseable）：
`schematics`, `material_entries`, `staging_areas`, `staging_area_inventory`, `claims`, `player_inventories`, `deputy_owners`

## 核心模块

- **StagingAreaSelector** — 准星选区模式：进入后关闭 GUI，左键设 pos1（红），右键设 pos2（蓝），Enter 确认，Esc 取消，HUD 显示操作提示和准星坐标
- **StagingAreaRenderer** — 备货区游戏内渲染（绿色/黄色线框 + 选区预览 + 名称标注），实现 MaLiLib IRenderer 接口
- **GuiMaterialList** — 材料清单 GUI（8 列布局 + 进度条 + 悬停详情 + 搜索 + 管理弹窗），含刷新、显示/隐藏线框、HUD 开关
- **GuiStagingAreaEditorNormal** — 备货区编辑器，含准星选区按钮（带悬浮提示说明两种模式）
- **GuiStagingAreaEditorSubRegion** — 子区域编辑器（坐标编辑 + 准星选角点）
- **InventoryWatcher** — 背包监控，含潜影盒扫描，通过白名单过滤只上报相关材料
- **CollaborationManager** — 服务端协作管理，每材料独立协作组，参与者背包计入进度
- **StagingAreaManager** — 服务端备货区管理，脏容器延迟扫描 + 容器库存统计
- **Configs** — 配置系统（通用/HUD/渲染三标签页），MaLiLib ConfigDouble/ConfigColor 等

## 当前开发阶段

下列 Phase 记录为既有功能开发历史，不表示 Foundation 已完成相同能力的迁移；完整重构当前状态以 [`docs/rewrite/progress.md`](docs/rewrite/progress.md) 为准。

### 已完成

- Phase 1：协作认领基础（Join/Leave/InventoryUpdate/QueryStatus 协议 + 背包监听 + HUD 渲染）
- Phase 2：备货区集成（编辑器 + 服务端管理 + 脏标记延迟扫描 + 游戏内渲染）
- Phase 3：进度条 + 悬停提示 + 准星选区 + 刷新列表
- Phase 4：负责人管理与批量分配（主/副负责人体系 + 批量分配 + 踢出 + 玩家列表 + 管理界面 + 材料过滤）

### 待开发（Phase 5）

仓库管理与搬运模式：
- 备货区子区域增加 `type` 字段（`staging_area` / `warehouse`）
- 收集模式（仓库 + 备货区 + 背包）和搬运模式（仅备货区 + 背包）
- ~~仓库标注渲染（按需扫描，线框 + 文字）~~ 已完成（beta.17）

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
