# WP10 准入、删除依赖与覆盖保全

> 基线：beta.18 主线 `be862365bc63b9df70f0cc110168439edd67b108`。本文在 beta.19 准入与解耦批次建立。2026-12-16用户进一步明确授权 beta.20 开始实际删除并默认Foundation；旧库不迁移，历史兼容与正式发布延后。本文继续作为覆盖和验收门槛，不把删除授权等同于允许丢失有效测试。
>
> **状态（2026-12-16 更新）**：beta.20 已按授权完成 WP10 实际退场并默认 Foundation（见 [统一进度 §4ZD](progress.md)）。§1、§3、§4、§5、§6 中带“历史／删除前”标注的段落是 beta.19 准入依据；实际删除结果与当前限制以 §2.1、§7、§8 及统一进度为准。

## 1. 准入结论（beta.19 审查；beta.20 已执行）

（beta.19 审查结论，历史）Foundation 的材料、团队、区域、库存、项目视图、客户端会话和独立存储主路径在 beta.19 时已闭合，多节点与双后端 CI 也证明当时组合可用。终审没有发现新的 Foundation 生产反向依赖 legacy 存储／协作实现。但双后端全绿不等于可以删除旧业务：公共网络组合根、公共测试归位、覆盖保全、CI／守卫改造和删除后实跑重算当时仍未完成。

当前可以实施的是有回归保护的中立化和测试解耦。真正进入删除波次前，必须同时满足：

1. ~~`NetworkLifecycle` 不再直接绑定 legacy 类型，公共单测不含 legacy 专属用例~~（beta.19 已实现并通过三节点完整矩阵）；
2. 本文每个保留行为都有明确等价测试或已移植测试，不能以删除测试换取编译通过；
3. 保留适配的命名与位置定稿，旧包、Hello、codec 和 wire 回归不会被误删；
4. 用户另行批准默认后端切换、旧库告知／迁移策略和实际删除波次；
5. 删除后的测试数量、注册集合、allowlist、CI 和演示后端按真实结果重建，不预写数字。

beta.20 执行结果（2026-12-16）：第 1 项由 beta.19 完成；第 2 项按 §5 完成 35 个 legacy 客户端入口的 17 项等价保留＋18 项移植（独立复核确认无覆盖缺口）；第 3 项的保留适配与 wire 回归见 §2 永久保留清单；第 4 项已获用户批准（删除旧业务、默认 Foundation、旧库不迁移）；第 5 项已按实跑重算，见统一进度 §4ZD。

## 2. 生产删除依赖（beta.19 执行前审查）与实删记录

以下 DAG 是 beta.19 执行前的审查结果，不代替删除时的机械重算。早期并列表述的“28 个候选文件”与“守卫闭包 26 个文件”两套估计口径的差异见 §2.1；实际删除以 §2.1 的 28 个精确路径为准。

| 波次 | 当前候选与依赖 | 准入状态 |
|---|---|---|
| W0 零调用门面 | `SyncMaterial.getShared*` 六项及精确基线例外 | beta.18 已完成 |
| W1 公共组合根与测试归位 | `NetworkLifecycle` 后端 port、`SyncMaterial` 组合根、公共网络测试、5 个 legacy 专属公共单测迁移、import 守卫 | beta.19 已实现并通过三节点完整矩阵，未删除业务 |
| W2 外部入口 | `SyncMaterial`、`BlockEntityMixin` 的 legacy 生命周期与容器事件接线 | beta.20 已实现并通过三节点矩阵，保留 Foundation 生命周期和事件；默认仅 Foundation |
| W3 旧业务原子簇 | legacy 网络适配、旧上下文／注册表、旧存储、协作、区域、发现、上传、容器事件及其互锁实现 | beta.20 已按用户授权原子删除并通过三节点矩阵，未保留第二套业务 |
| W4 旧解析／统计引擎 | parser、cache、线程池、statistics engine 及接口 | beta.20 已删除旧实现并通过三节点矩阵；shared litematic pipeline 与 decoder 保留 |
| W5 测试层与夹具 | `src/legacytest`、`src/gametest`、legacy optional 分支、`BackendIsolationProbe`、`OptionalLegacyBackendProbe` 及对应 run | 18 项独有覆盖已移植并补强且三节点通过；旧层与探针已删除，公共协议／wire 测试保留 |
| W6 构建、守卫、CI、文档 | source set、`legacyTest`、测试 mod、基线、Python 合同、CI 步骤、demo 后端与进度文档 | 已更新为 Foundation／optional Foundation并通过三节点矩阵，demo 切 1.21.8 Foundation suite；最终数量按实跑重算 |

永久保留：Hello、`ProtocolVersion`／`ProtocolHandshake`／`ClientProtocolState`、payload 注册与全部已发布 packet／codec、能力门、`NetworkValidation`、`ServerIdentity`、Foundation 四个网络适配及投递跟踪、`ModNetworkHandlerClient` 旧 S2C 接收、shared 全部业务、旧库文件名与备份逻辑、MaLiLib 客户端外壳、有效 wire 回归及协议 1—4 回退。名称含 `Legacy` 不等于可删，例如 `LegacyWireGoldenTest` 是冻结线格式证据；旧 packet 类也不是 legacy 业务。

### 2.1 实际删除清单（beta.20，2026-12-16）

`src/main/java` 生产文件实际删除 **28 个**，与早期“28 个候选文件”一致；可用 `git diff --diff-filter=D 955bc18..5f85147 -- src/main/java` 复算。逐项路径：

```text
src/main/java/net/syncmaterial/syncmaterial/adapter/minecraft/LegacyContainerEvents.java
src/main/java/net/syncmaterial/syncmaterial/api/MaterialStatisticsEngine.java
src/main/java/net/syncmaterial/syncmaterial/engine/DefaultMaterialStatisticsEngine.java
src/main/java/net/syncmaterial/syncmaterial/engine/LitematicaParser.java
src/main/java/net/syncmaterial/syncmaterial/engine/impl/DefaultLitematicaParser.java
src/main/java/net/syncmaterial/syncmaterial/engine/impl/StatisticsProcessor.java
src/main/java/net/syncmaterial/syncmaterial/engine/internal/MaterialCache.java
src/main/java/net/syncmaterial/syncmaterial/engine/internal/ParsingThreadPool.java
src/main/java/net/syncmaterial/syncmaterial/network/LegacyNetworkAdapter.java
src/main/java/net/syncmaterial/syncmaterial/network/LegacyNetworkDispatch.java
src/main/java/net/syncmaterial/syncmaterial/network/LegacyProjectViewNetworkAdapter.java
src/main/java/net/syncmaterial/syncmaterial/network/LegacyWarehouseNetworkAdapter.java
src/main/java/net/syncmaterial/syncmaterial/network/ModNetworkHandler.java
src/main/java/net/syncmaterial/syncmaterial/network/Phase4Handler.java
src/main/java/net/syncmaterial/syncmaterial/server/CollaborationManager.java
src/main/java/net/syncmaterial/syncmaterial/server/DatabaseQueryService.java
src/main/java/net/syncmaterial/syncmaterial/server/PlacementsUtil.java
src/main/java/net/syncmaterial/syncmaterial/server/SchematicDatabase.java
src/main/java/net/syncmaterial/syncmaterial/server/SchematicFolderWatcher.java
src/main/java/net/syncmaterial/syncmaterial/server/SchematicUploadListener.java
src/main/java/net/syncmaterial/syncmaterial/server/StagingAreaManager.java
src/main/java/net/syncmaterial/syncmaterial/server/legacy/LegacyProjectProgressReader.java
src/main/java/net/syncmaterial/syncmaterial/server/legacy/LegacySchematicIngest.java
src/main/java/net/syncmaterial/syncmaterial/server/legacy/LegacyServerContext.java
src/main/java/net/syncmaterial/syncmaterial/server/legacy/LegacyServerRegistry.java
src/main/java/net/syncmaterial/syncmaterial/server/legacy/LegacySubscriptions.java
src/main/java/net/syncmaterial/syncmaterial/server/legacy/LegacySyncmaticaDiscovery.java
src/main/java/net/syncmaterial/syncmaterial/server/legacy/LegacyTickTasks.java
```

- 同批修改 4 个既有生产文件：`SyncMaterial.java`（组合根只注册 Foundation）、`mixin/BlockEntityMixin.java`（容器事件只派发 Foundation 区域事件）、`network/FoundationDeliveryTracker.java`、`network/NetworkLifecycle.java`（移除仅旧测试使用的注册入口）。
- 测试层同批删除 78 个文件：`src/legacytest/java` 32、`src/gametest/java` 40、`src/test/java` 3（`MaterialCacheTest`、`StatisticsProcessorTest`、`ParsingThreadPoolTest`）、`src/gametestcommon/java` 1（`BackendIsolationProbe`）、`src/optionaltest/java` 1（`OptionalLegacyBackendProbe`）、`src/gametest/resources` 1；连同生产文件共删除 106 个文件。
- 旧口径说明：beta.19 准入稿并列的“守卫闭包 26 个文件”没有落盘路径。以该时点（`955bc18`）代码按当时守卫规则机械复算：`legacy_production_names` 为 24 个名字（`OwnerManager` 当时已无对应文件，实际存在 23 个），`src/main/java` 中引用 legacy 生产类的文件 25 个，守卫 allowlist 覆盖的 `src/main` 文件 7 个，均不能精确复现 26。26 属早期审查估计，已作废；删除记录统一以本节 28 个生产文件为准（统一进度 §4ZD 原写的“32 个”已同步更正为 28 个）。

## 3. 公共测试与探针处置（beta.19 决定；旧测试层已在 beta.20 删除）

- `LitematicaParserUnitTest`、`DefaultLitematicaParserLifecycleTest`、`MaterialStatisticsEngineTest`、`DefaultMaterialStatisticsEngineLifecycleTest`、`PlacementsUtilTest` 是 legacy 专属测试，beta.19 只改变源码层归属，不减少用例；这些用例在 beta.20 随旧测试层与旧引擎一并退役（见 §2.1）。
- `NetworkLifecycleTest` 的 Foundation／中立行为保留在公共层（beta.20 后仍在 `src/test`）；legacy 注册与 receiver 表面断言移入 `legacyTest`，不能用 mock legacy 类型维持公共层表面解耦。`legacyTest` 与旧层已在 beta.20 删除。
- `NetworkSurfaceContractTest` 保留 Foundation 15 个业务 receiver 与 Hello 归属；legacy 对照在旧测试层保留到实际删除。
- `BackendIsolationProbe` 曾是 Foundation 不安装旧上下文、不开旧库的必要负向证据，已在 beta.20 随旧测试层同批删除。现有替代证据为正向 runtime/store 断言（含 `LegacyDatabaseBackupTest`）与运行目录旧库文件扫描（守卫 `foundation_run_database_problems`）；未新增单独的 jar 无旧业务类断言，旧类已不在源码与构建产物中。
- optional 的 legacy 正常路径与旧库查询随旧后端退场；Foundation 缺依赖双入口保留。`import_boundary`同时扫描 optional 测试，但只允许 `OptionalLegacyBackendProbe` 在指定方法中读取指定 legacy 符号，其他 optional 引用、复制路径或状态写入均失败。

## 4. 客户端覆盖分类规则（beta.19 映射规则；beta.20 已执行）

下表覆盖 beta.19 注册的 35 个 legacy 客户端入口（已在 beta.20 退役，保留删除前分类与已落实结果）。分类含义：

- **等价保留**：已有明确 Foundation／common 场景或共享测试。删除前仍须核对断言范围，不能只按类名相似认定。
- **先移植**：仍有独立行为或证据，必须在 Foundation／中立层补齐后才允许删除原入口。
- **随后端删除**：只验证旧实现自身而不对应保留行为。当前 35 个客户端入口没有可以不经映射直接归入此类的项目。

任何新增测试或后续重命名都要同步更新此表；未列入、映射为空或断言明显减弱均阻断删除。

## 5. 35 个 legacy 客户端入口逐项映射

| legacy 入口（省略 `…gametest.client.`） | 当前分类 | 等价证据或删除前动作 |
|---|---|---|
| `SmokeTestClientGameTest` | 等价保留 | Foundation 客户端真实启动、连接与握手入口已覆盖；删除时复核基础断言 |
| `InventorySyncClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationInventorySyncClientGameTest`：背包全量／增量同步、零观测与重复上报保持等价 |
| `DisconnectCleanupClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationDisconnectCleanupClientGameTest`：断线清理、替换连接与迟到回调保留真实场景 |
| `HudToggleDataFlowClientGameTest` | 等价保留 | 与 `FoundationActiveProjectBackgroundUpdateClientGameTest` 的 HUD 数据流契约对应，删除前逐条核对 |
| `StagingAreaSelectionClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationStagingAreaSelectionClientGameTest`：准星选区、返回界面、租约与输入路径真实覆盖 |
| `PickupHighlightClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationPickupHighlightClientGameTest`：Mixin 容器高亮与取货开关保留，不只测纯函数过滤 |
| `WarehouseCrudClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationWarehouseCrudClientGameTest`：仓库 CRUD、持久化与界面回包；区域 CRUD 另由 `FoundationAreaCrudClientGameTest` 覆盖 |
| `OwnerManagementClientGameTest` | 等价保留 | `FoundationTeamOwnerClientGameTest`；负责人权限与广播逐条核对 |
| `MultiplayerClaimBroadcastClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationMultiplayerClaimBroadcastClientGameTest`：多人旁观者广播与连接隔离不再只靠单人测试 |
| `MaterialListOpenClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationMaterialListOpenClientGameTest`：材料页打开、订阅与关闭行为显式映射 |
| `BatchAssignKickClientGameTest` | 等价保留 | `FoundationTeamAssignKickClientGameTest`；合法部分成功、踢人清理与广播核对 |
| `RefreshPickupClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationRefreshPickupClientGameTest`：手动刷新、取货兴趣与恢复路径真实覆盖 |
| `LegacyPickupRefRefreshClientGameTest` | 等价保留 | 与 `FoundationPickupRefRefreshClientGameTest` 共用场景 |
| `LeaveAndUnsubscribeClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationLeaveAndUnsubscribeClientGameTest`：主动退出、删除退订与迟到响应对等覆盖 |
| `WarehousePickupIndicatorClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationWarehousePickupIndicatorClientGameTest`：取货指示器与容器交互保留 |
| `WarehouseContainerPushClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationWarehouseContainerPushClientGameTest`：容器增量推送、引用集合变化与空快照覆盖 |
| `MaterialListSortClientGameTest` | 等价保留 | 排序由 common 生产 UI 场景覆盖；删除前确认所有排序键和方向 |
| `ConfigPersistenceClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationConfigPersistenceClientGameTest`：后端无关配置往返保留在中立客户端入口 |
| `ConcurrencyClaimsClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationConcurrencyClaimsClientGameTest`：并发认领去重、幂等与广播使用多人场景 |
| `OwnerActionConflictClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationOwnerActionConflictClientGameTest`：转让／副负责人冲突与事务权限对等覆盖 |
| `StressContainerPushClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationStressContainerPushClientGameTest`：压力与推送预算作为后续负载证据保留 |
| `StagingAreaScanPerfClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationStagingAreaScanPerfClientGameTest`：扫描性能与日志口径保留为非硬阈值证据 |
| `StagingAreaSnapshotClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationStagingAreaSnapshotClientGameTest`：区域快照、坐标与库存投影真实覆盖 |
| `StagingAreaEditorClientGameTest` | 已移植（beta.20） | 已迁移至 `FoundationStagingAreaEditorClientGameTest`：编辑器输入、自动保存、返回与围栏覆盖；beta.19 共享工作副本回归另计 |
| `LegacyServerReopenClientGameTest` | 等价保留 | `FoundationDisconnectReopenClientGameTest` 覆盖关服重开；旧后端专属生命周期仍由旧层保留到删除 |
| `ProductionUiClientGameTest` | 等价保留（行为） | common `ProductionUiScenario` 双后端复用；legacy 26 图视觉档案与 Foundation 图集差异另行确认 |
| `ClaimIntentClosedLoopClientGameTest` | 等价保留 | `FoundationClaimIntentClosedLoopClientGameTest` |
| `ActiveProjectBackgroundUpdateClientGameTest` | 等价保留 | `FoundationActiveProjectBackgroundUpdateClientGameTest` |
| `CarriedItemHudHighlightClientGameTest` | 等价保留 | 与 `FoundationCarriedItemHudHighlightClientGameTest` 共用场景 |
| `WarehouseRefPopupClientGameTest` | 等价保留 | 与 `FoundationWarehouseRefPopupClientGameTest` 共用场景 |
| `ClientSessionLifecycleClientGameTest` | 等价保留 | 与 `FoundationClientSessionLifecycleClientGameTest` 共用场景 |
| `StagingAreaDimensionChangeClientGameTest` | 等价保留 | 与 `FoundationStagingAreaDimensionChangeClientGameTest` 共用场景；beta.19 另修到达证据 |
| `ProjectPreviewSwitchClientGameTest` | 等价保留 | 与 `FoundationProjectPreviewSwitchClientGameTest` 共用场景 |
| `LegacyProjectDeletionClientGameTest` | 等价保留 | `FoundationProjectDeletionClientGameTest`；删除、退订和旧响应核对 |
| `LegacyDimensionPickupClientGameTest` | 等价保留 | `FoundationDimensionPickupClientGameTest`；跨维度取货与旧世界隔离核对 |

原生等价保留 17 项，beta.20 已移植 18 项（合计 35 个 legacy 客户端入口，逐项对应上表）；18 项移植的断言范围已由独立只读复核确认等价、无覆盖缺口。当前 Foundation 客户端注册入口为 38 项，构成为：

- 33 项与上表 35 行对应：其中 31 行各自对应 1 个 Foundation 入口；`MaterialListSortClientGameTest` 与 `ProductionUiClientGameTest` 共用 `FoundationProductionUiClientGameTest`，`HudToggleDataFlowClientGameTest` 与 `ActiveProjectBackgroundUpdateClientGameTest` 共用 `FoundationActiveProjectBackgroundUpdateClientGameTest`（4 行共用 2 个入口），故不同入口数为 31＋2＝33；
- 5 项为 beta.19 之前已有的 Foundation 专属入口，不在 legacy 35 行内：`FoundationAreaCrudClientGameTest`、`FoundationPickupFreshnessClientGameTest`、`FoundationPlacementDiscoveryClientGameTest`、`FoundationSyncmaticaEventsClientGameTest`、`MaterialResolverOracleClientGameTest`（均于 2026-12-14 的 `cf4b562` 已存在，并非 legacy 入口改名）。

各组均已完成真实客户端定向验证；最终仍以三节点完整矩阵为准，不能只凭类名或注册数量认定覆盖。

## 6. 其他测试层与服务端证据（删除前清单；执行结果见 §2.1 与统一进度 §4ZD）

- `src/legacytest` 的旧数据库、watcher、ingest、上下文和旧网络测试多数随后端删除，但共享事务、迁移、发现、区域、协作与团队测试必须保留。不能用 shared 测试数量增加证明某个旧行为自动等价。（beta.20 已删除整个 `src/legacytest`、`src/gametest` 层；共享事务、迁移、发现、区域、协作与团队测试保留在 `shared/src/test` 与 `src/test`。）
- 服务端口径：删除前为 40 个注册方法＋vanilla `always_pass`＝41；删除后每节点为 Foundation 2 个类 19 个 `@GameTest` 方法（optional 缺依赖为 3 个方法），团队场景与 shared 测试承接其余行为。逐方法映射未单独成表，最终覆盖以三节点运行日志、注册元数据与 shared 测试为准；没有映射的方法不得直接消失。
- `MockBot.despawn` 如被移植测试复用，应从旧业务 handler 改为公共 `NetworkLifecycle` 断线入口；中立夹具可移动，旧数据库夹具不得保留为生产后门。（旧测试夹具已随旧测试层在 beta.20 删除；移植场景使用 Foundation／公共夹具。）
- 旧协议 1—4 兼容不依赖 legacy GameTest 的存在：Foundation 模拟 v4 投影、共用场景和 wire golden 必须保留。历史真实二进制验证仍按用户决策延后到首个稳定版后。

## 7. 删除与验收门禁（执行记录见 §2.1 与统一进度 §4ZD）

1. 每一波先列具体文件和测试映射，再改构建／守卫；不允许先删后补证据。
2. 每波完成三节点构建、shared／平台单测、服务端、客户端和缺依赖验证；完整退场后还需 clean、禁用缓存与源码指纹一致性检查。
3. 测试数量由 JUnit XML、注册表和运行日志实算，不能把旧 41／35／40+1 等口径硬编码到新终态。
4. 保留协议 5／最低兼容 1、schema 3、Hello 与已发布包线格式；历史兼容验证不因此提前宣称完成。
5. demo 已切换为 1.21.8 Foundation 完整套件（38 个入口，见统一进度 §4ZD）；公开媒体仅在统一 summary 成功后发布，不能沿用已删除的 legacy 入口。
6. 正式服切换、打 tag、release、旧库导入／迁移和视觉终稿均需用户另行批准。

## 8. 当前明确保留的限制

- 默认后端已为 Foundation（beta.20，2026-12-16）；旧库只备份、不导入／迁移／覆盖／删除原文件，首建库备份与旧库后续变化之间的告知文案尚未定稿。
- 历史协议与真实历史客户端兼容延后到首个稳定版后，以稳定版协议作为新的协议 1 基线；当前保留协议 5／最低兼容 1／schema 3 与必要旧包适配，不主动拒绝旧连接。
- 公开媒体完整 SHA-256／manifest 对照受网络限制，不能以页面可访问替代。
- Fabric `NetworkSynchronizer` 时序与一次 SQLite 关闭超时均保留失败记录，重跑通过不等于已从底层根治。
- 临时工作树与证据目录保留，清理需核对独有改动并另行确认。
