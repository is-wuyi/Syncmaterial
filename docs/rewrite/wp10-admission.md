# WP10 准入、删除依赖与覆盖保全

> 基线：beta.18 主线 `be862365bc63b9df70f0cc110168439edd67b108`。本文在 beta.19 准入与解耦批次建立。2026-12-16用户进一步明确授权 beta.20 开始实际删除并默认Foundation；旧库不迁移，历史兼容与正式发布延后。本文继续作为覆盖和验收门槛，不把删除授权等同于允许丢失有效测试。

## 1. 当前结论

Foundation 的材料、团队、区域、库存、项目视图、客户端会话和独立存储主路径已经闭合，多节点与双后端 CI 也证明当前组合可用。终审没有发现新的 Foundation 生产反向依赖 legacy 存储／协作实现。但双后端全绿不等于可以删除旧业务：公共网络组合根、公共测试归位、覆盖保全、CI／守卫改造和删除后实跑重算仍未完成。

当前可以实施的是有回归保护的中立化和测试解耦。真正进入删除波次前，必须同时满足：

1. ~~`NetworkLifecycle` 不再直接绑定 legacy 类型，公共单测不含 legacy 专属用例~~（beta.19 已实现并通过三节点完整矩阵）；
2. 本文每个保留行为都有明确等价测试或已移植测试，不能以删除测试换取编译通过；
3. 保留适配的命名与位置定稿，旧包、Hello、codec 和 wire 回归不会被误删；
4. 用户另行批准默认后端切换、旧库告知／迁移策略和实际删除波次；
5. 删除后的测试数量、注册集合、allowlist、CI 和演示后端按真实结果重建，不预写数字。

## 2. 生产删除依赖（执行前重新生成）

以下 DAG 是当前审查结果，不代替删除时的机械重算。文档中的 28 个候选文件与守卫闭包的 26 个文件采用了不同计数口径，删除时必须列出具体路径并解释差异，不能只引用数字。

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

## 3. 公共测试与探针处置

- `LitematicaParserUnitTest`、`DefaultLitematicaParserLifecycleTest`、`MaterialStatisticsEngineTest`、`DefaultMaterialStatisticsEngineLifecycleTest`、`PlacementsUtilTest` 是 legacy 专属测试，beta.19 只改变源码层归属，不减少用例。
- `NetworkLifecycleTest` 的 Foundation／中立行为保留在公共层；legacy 注册与 receiver 表面断言移入 `legacyTest`，不能用 mock legacy 类型维持公共层表面解耦。
- `NetworkSurfaceContractTest` 保留 Foundation 15 个业务 receiver 与 Hello 归属；legacy 对照在旧测试层保留到实际删除。
- `BackendIsolationProbe` 目前仍是 Foundation 不安装旧上下文、不开旧库的必要负向证据，保留到 legacy 实际删除同批。删除后以正向 runtime/store 断言、运行目录旧库文件扫描和 jar 类不存在检查共同替代。
- optional 的 legacy 正常路径与旧库查询随旧后端退场；Foundation 缺依赖双入口保留。`import_boundary`同时扫描 optional 测试，但只允许 `OptionalLegacyBackendProbe` 在指定方法中读取指定 legacy 符号，其他 optional 引用、复制路径或状态写入均失败。

## 4. 客户端覆盖分类规则

下表覆盖当前注册的 35 个 legacy 客户端入口。分类含义：

- **等价保留**：已有明确 Foundation／common 场景或共享测试。删除前仍须核对断言范围，不能只按类名相似认定。
- **先移植**：仍有独立行为或证据，必须在 Foundation／中立层补齐后才允许删除原入口。
- **随后端删除**：只验证旧实现自身而不对应保留行为。当前 35 个客户端入口没有可以不经映射直接归入此类的项目。

任何新增测试或后续重命名都要同步更新此表；未列入、映射为空或断言明显减弱均阻断删除。

## 5. 35 个 legacy 客户端入口逐项映射

| legacy 入口（省略 `…gametest.client.`） | 当前分类 | 等价证据或删除前动作 |
|---|---|---|
| `SmokeTestClientGameTest` | 等价保留 | Foundation 客户端真实启动、连接与握手入口已覆盖；删除时复核基础断言 |
| `InventorySyncClientGameTest` | 已移植（beta.20） | 背包全量／增量同步、零观测与重复上报行为需中立或 Foundation 对等 |
| `DisconnectCleanupClientGameTest` | 已移植（beta.20） | 断线清理、替换连接和迟到回调需保留真实场景 |
| `HudToggleDataFlowClientGameTest` | 等价保留 | 与 `FoundationActiveProjectBackgroundUpdateClientGameTest` 的 HUD 数据流契约对应，删除前逐条核对 |
| `StagingAreaSelectionClientGameTest` | 已移植（beta.20） | 准星选区、返回界面、租约和输入路径需真实客户端覆盖 |
| `PickupHighlightClientGameTest` | 已移植（beta.20） | Mixin 容器高亮与取货开关需保留，不能只测纯函数过滤 |
| `WarehouseCrudClientGameTest` | 已移植（beta.20） | 仓库 CRUD、持久化和界面回包需显式对应 `FoundationAreaCrudClientGameTest` 或补缺口 |
| `OwnerManagementClientGameTest` | 等价保留 | `FoundationTeamOwnerClientGameTest`；负责人权限与广播逐条核对 |
| `MultiplayerClaimBroadcastClientGameTest` | 已移植（beta.20） | 多人旁观者广播和连接隔离不能只靠单人测试替代 |
| `MaterialListOpenClientGameTest` | 已移植（beta.20） | 材料页打开、订阅与关闭行为需明确映射，不能假定生产 UI 场景全覆盖 |
| `BatchAssignKickClientGameTest` | 等价保留 | `FoundationTeamAssignKickClientGameTest`；合法部分成功、踢人清理与广播核对 |
| `RefreshPickupClientGameTest` | 已移植（beta.20） | 手动刷新、取货兴趣与恢复路径需真实覆盖 |
| `LegacyPickupRefRefreshClientGameTest` | 等价保留 | 与 `FoundationPickupRefRefreshClientGameTest` 共用场景 |
| `LeaveAndUnsubscribeClientGameTest` | 已移植（beta.20） | 主动退出、删除退订和迟到响应需对等覆盖 |
| `WarehousePickupIndicatorClientGameTest` | 已移植（beta.20） | 取货指示器与容器交互需保留 |
| `WarehouseContainerPushClientGameTest` | 已移植（beta.20） | 容器增量推送、引用集合变化与空快照需覆盖 |
| `MaterialListSortClientGameTest` | 等价保留 | 排序由 common 生产 UI 场景覆盖；删除前确认所有排序键和方向 |
| `ConfigPersistenceClientGameTest` | 已移植（beta.20） | 后端无关配置往返，应移到中立客户端入口，不得随后端删除 |
| `ConcurrencyClaimsClientGameTest` | 已移植（beta.20） | 并发认领去重、幂等和广播需多人场景 |
| `OwnerActionConflictClientGameTest` | 已移植（beta.20） | 转让／副负责人冲突和事务权限需对等覆盖 |
| `StressContainerPushClientGameTest` | 已移植（beta.20） | 压力与推送预算属于 WP11 负载证据，不能只保留正确性小场景 |
| `StagingAreaScanPerfClientGameTest` | 已移植（beta.20） | 扫描性能与日志口径需保留为非硬阈值证据或另行批准降级 |
| `StagingAreaSnapshotClientGameTest` | 已移植（beta.20） | 区域快照、坐标和库存投影需真实覆盖 |
| `StagingAreaEditorClientGameTest` | 已移植（beta.20） | 编辑器输入、自动保存、返回与围栏需覆盖；beta.19 共享工作副本回归也计入但不能自动视为全等价 |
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

原生等价保留 17 项，beta.20 已移植 18 项，Foundation 客户端注册入口合计 38 项。各组均已完成真实客户端定向验证；最终仍以三节点完整矩阵为准，不能只凭类名或注册数量认定覆盖。

## 6. 其他测试层与服务端证据

- `src/legacytest` 的旧数据库、watcher、ingest、上下文和旧网络测试多数随后端删除，但共享事务、迁移、发现、区域、协作与团队测试必须保留。不能用 shared 测试数量增加证明某个旧行为自动等价。
- 服务端 40 个注册方法及 vanilla `always_pass` 的 41 口径，删除时要逐方法映射到 Foundation 19 个服务端方法、团队场景和 shared 测试；没有映射的方法同样不得直接消失。
- `MockBot.despawn` 如被移植测试复用，应从旧业务 handler 改为公共 `NetworkLifecycle` 断线入口；中立夹具可移动，旧数据库夹具不得保留为生产后门。
- 旧协议 1—4 兼容不依赖 legacy GameTest 的存在：Foundation 模拟 v4 投影、共用场景和 wire golden 必须保留。历史真实二进制验证仍按用户决策延后到首个稳定版后。

## 7. 删除与验收门禁

1. 每一波先列具体文件和测试映射，再改构建／守卫；不允许先删后补证据。
2. 每波完成三节点构建、shared／平台单测、服务端、客户端和缺依赖验证；完整退场后还需 clean、禁用缓存与源码指纹一致性检查。
3. 测试数量由 JUnit XML、注册表和运行日志实算，不能把旧 41／35／40+1 等口径硬编码到新终态。
4. 保留协议 5／最低兼容 1、schema 3、Hello 与已发布包线格式；历史兼容验证不因此提前宣称完成。
5. 最终 demo 后端与公开媒体套餐需单独定案；当前 demo 仍以 1.21.8 legacy 完整套件为基线，不能在删除后沿用不存在的入口。
6. 正式服切换、打 tag、release、旧库导入／迁移和视觉终稿均需用户另行批准。

## 8. 当前明确保留的限制

- 默认仍为 legacy，旧库只备份；首建库备份与旧库后续变化之间的告知文案尚未定稿。
- 公开媒体完整 SHA-256／manifest 对照受网络限制，不能以页面可访问替代。
- 26.2 取货新鲜度与跨维度测试正在做确定性加固，不能把重跑通过当作时序问题已根治。
- 临时工作树与证据目录保留，清理需核对独有改动并另行确认。
