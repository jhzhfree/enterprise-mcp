# 自定义 OA 工单接入

员工使用 Octop 的工作负载身份访问 enterprise-mcp。网关按照服务、工具和工单授权调用 OA HTTPS 适配器。处理动作经独立审批后由网关转发。OA 校验当前办理人、工单状态和版本，并在同一个业务事务中保存处理结果和幂等回执。

```mermaid
sequenceDiagram
    participant E as 员工与 Octop 客户端
    participant G as enterprise-mcp
    participant R as 独立审核人
    participant O as OA 适配器
    E->>G: get_oa_work_order（工单号）
    G->>O: 签名 GET（办理人账号与工单）
    O-->>G: 返回标题、状态和版本
    G-->>E: 交付工单详情
    E->>G: process_oa_work_order（版本、动作、意见、请求键）
    G-->>E: WRITE_APPROVAL_REQUIRED
    R->>G: 按原载荷摘要审批
    E->>G: 用相同请求键和参数执行
    G->>O: 签名 POST（原文摘要与幂等键）
    O-->>G: APPLIED 或 STALE 业务回执
    G-->>E: 经工具结果交付回执
```

## 对接合同

| 用途 | MCP 工具 | OA 适配器接口 |
| --- | --- | --- |
| 按工单号查询 | `get_oa_work_order` | `GET /oa/v1/work-orders/{workOrderId}` |
| 处理已审批工单 | `process_oa_work_order` | `POST /oa/v1/work-orders/{workOrderId}/decisions` |

`asset_id` 对应 OA 工单号。单个授权最多包含 100 个具体资产。该合同适合按已知单号查询。批量待办目录应按队列单独发布读能力，并在 OA 复核员工范围。查询返回标题、状态和版本，办理人使用已签名的执行账号。

处理工具接收 `action`（`COMPLETE` 或 `RETURN`）、`expected_version`（查询返回的版本）、`comment`（1 至 256 字符，含非空白内容）和 `request_key`（本次请求的 UUID）。入口映射为 `action`、`expectedVersion` 和 `comment`。OA 将 `PENDING` 工单更新为 `COMPLETED` 或 `RETURNED`，并增加版本号。工单状态或版本已变化时，OA 返回 `STALE`，动作未执行。业务回执中的 `APPLIED` 表示动作已执行。退回后的分派和重新打开由接入方的 OA 工作流负责。

机器可读文件可用于开发、发布和验收。[OA HTTPS OpenAPI](examples/oa-work-orders.openapi.json) · [网关连接目录](examples/oa-work-orders.connectors.json) · [查询能力](examples/oa-work-order-read.capability.json) · [处理能力](examples/oa-work-order-process.capability.json)

## 身份与审批

1. 在 OA 为参与员工分配个人账号和可办理的工单。连接设为 `EMPLOYEE_DELEGATION`。测试和生产分别使用独立的连接、HTTPS 地址、断言密钥及员工凭据命名空间。网关保存账号与秘密引用，OA 识别由该凭据代表的员工。
2. 为 Octop 中的私人专家登记工作负载客户端，受众对应实际 Modern MCP 地址，例如 `https://mcp.example.com/mcp/acme/oa-work-orders/modern`。在网关把这个客户端绑定为员工的 Agent 主体。审核人在业务连接中将该主体委托到已存在的 OA 个人账号，填写受众对应的客户端 ID、账号、个人凭据引用、工单集合和有效期。[工作负载和委托配置](production.md#预配员工账号委托)
3. 将 OA 连接和操作加入 `EMP_CONNECTORS_FILE` 指定的目录，用 `check-connectors` 预检。将查询与处理能力作为工具发布到 `oa-work-orders` 服务，审核并激活该版本。给员工主体授予连接、发现、调用以及相应工单号。处理能力另需 `submitWrite` 和 `EMP_ENABLE_WRITES=true`。员工 JWT 用当前专家和目标服务换取，由调用客户端持有。网关策略和 OA 的现时办理权限均须通过。[目录预检](production.md#上线前检查连接器目录) · [管理 API](openapi.yaml)
4. 首次调用处理工具创建申请，返回 `WRITE_APPROVAL_REQUIRED` 及 `write_request_id`。审核人按载荷摘要确认工单号、版本、动作、意见和执行账号。审核通过后，提交人调用同一工具并使用原 `request_key` 与原参数。每次真实写入前，网关复核当前授权、连接与审批。

调用方可用 `resources/read` 查询 `emp://write-requests/status?key=<原 request_key>`。`expires_at` 为 UTC 审批截止时间，待审批或已批准的申请超过截止时间时返回 `EXPIRED`。`state=SUCCEEDED` 表示网关收到了符合合同的业务回执。使用 `receipt.outcome` 判断工单是否变更。若是 `STALE`，重新查询工单，确认新版本后使用新的请求键和新的审批。若网关返回 `WRITE_OUTCOME_UNKNOWN`，按原 `write_request_id` 与 OA 回执核对并对账。[状态与对账](integration.md#查询审批写入和对账状态)

网关审核人可在 **跨服务审批 → 待审核 / 待对账** 输入完整审批号，或用 `GET /api/admin/v1/write-queue?queue=REVIEW&approvalId=<审批号>` 精确定位。搜索范围仍由所选队列、服务和审核人的租户限定。查询待对账时可叠加 `requestedOnly=true`。

点击 **按审批号打开记录** 可查看当前租户内已退出待办队列的历史审批。待对账申请要求审核人显式选择结论并填写核实证据。网关配置 `EMP_WRITE_APPROVAL_TTL_SECONDS` 可调整新申请有效期，默认 900 秒。 [生产部署](production.md)

### 只提交审批和恢复提交

支持现代 MCP 的调用方可通过 `io.enterprisemcp/writeRequests/submit` 单独提交审批。沿用 OA 服务 `/modern` 地址、受众和员工授权。请求的 `Mcp-Method` 与 JSON-RPC `method` 均为扩展方法，`params.name` 为 `process_oa_work_order`，`params.arguments` 为原工具输入，包含同一 `request_key`。协议版本和客户端能力按现代 MCP 请求传递。

响应的 `result.structuredContent` 包含审批编号 `id`、`tool`、`asset` 和 `state`。网关按同一调用主体、服务和请求键在审批台账中查找。尚未受理时创建 `PENDING` 记录，重复提交原参数时返回原记录，修改参数返回 `WRITE_KEY_CONFLICT`。网关在审批台账事务中决定处理方式。补交已批准申请时返回 `APPROVED`，业务执行仍由获批后的 `tools/call` 触发。授权、委托账号和发布版本检查在提交时照常执行。旧版网关不支持此方法，部署时先更新网关再启用 Hub 的补交入口。

### 撤回原申请

现代 MCP 客户端可在同一 `/modern` 地址调用 `io.enterprisemcp/writeRequests/withdraw`。将 `Mcp-Method` 和 JSON-RPC `method` 设为此方法，在 `params` 中传入 `name`（原工具键）、`request_key`（原请求键）和 `asset_id`（原工单）。网关复核当前服务、调用主体、工具和资产范围。委托写入还校验原员工委托主体。

尚未过期的 `PENDING` 和 `APPROVED` 申请可以撤回。成功后返回原 `id`、`tool`、`asset` 及 `state=WITHDRAWN`，审批队列移除该申请，台账保留记录并写入 `WRITE_WITHDRAW` 审计事件。重复撤回已撤回的申请返回同一结果。若执行先取得审批台账的锁并开始，撤回返回 `WRITE_WITHDRAWAL_CONFLICT`，执行与回执按原流程处理。撤回先完成时，后续 `tools/call` 返回 `WRITE_WITHDRAWN`。撤回本身不调用 OA。

Flyway V18 为现有审批台账增加 `WITHDRAWN` 状态。启用 Hub 的撤回入口前，所有网关实例都应能识别新状态。

### 查看申请时间线

可在同一服务端点使用 `resources/read` 查询 `emp://write-requests/timeline?key=<原 request_key>`。Modern 协议将同一 URI 填入 `Mcp-Name`。网关复用状态查询的提交主体、工具及资产授权校验，按审批台账绑定的服务和发布版本读取对应审计记录。

资源保留原 `id`、`tool` 和 `asset` 供调用方匹配，`events` 按记录顺序返回，每项只含 `event` 和 UTC 时间 `at`。事件覆盖提交、批准、拒绝、执行开始、回执登记、执行结果未知、两种对账结论和撤回。`RECEIPT_RECORDED` 表示网关收到了符合契约的业务回执，具体业务结果可另读状态与回执。未保留审计记录时 `events` 可以为空。内部审核说明、操作主体和业务参数由管理台按原权限提供。

Flyway V19 为现有审计表增加审批时间线索引。查询可使用已有生命周期审计记录。

### 员工请求对账

调用方可在同一 `/modern` 地址调用 `io.enterprisemcp/writeRequests/requestReconciliation`，使用该值作为 `Mcp-Method` 和 JSON-RPC `method`，并在 `params` 中传入 `name`、`request_key` 和 `asset_id`。网关复核原提交主体、原工具和资产的当前授权。结果处于 `UNKNOWN` 时登记首次请求，其他状态在没有登记记录时返回 `WRITE_RECONCILIATION_NOT_NEEDED`。

成功结果的 `structuredContent` 包含原审批编号、状态和 UTC 时间 `reconciliation_requested_at`。相同申请的重试返回原时间与最新状态。`resources/read` 状态资源也会返回登记时间；时间线包含 `RECONCILIATION_REQUESTED`。网关审计记录 `WRITE_RECONCILE_REQUEST`，审核人可在现有待对账队列和详情中看到该标记。OA 的业务结果仍由审核人核实后登记。

Flyway V20 在审批台账中增加可空登记时间。旧申请在升级后的第一次有效请求时写入此时间。

在 **跨服务审批 → 待对账** 勾选 **仅员工请求** 后点击 **查询**，按登记标记筛选本租户待对账记录。服务标识可同时使用。`GET /api/admin/v1/write-queue?queue=RECONCILE&requestedOnly=true` 在分页前应用同样的条件，续页沿用过滤参数。对账结论登记后，原记录在历史详情中仍可查看。

## OA 实现约定

- 使用 HTTPS 并验证入口的调用方。网关请求带有 `X-EMP-Assertion` 和个人 `Authorization: Bearer`。适配器复核签名、短期有效期、租户、操作、工单和 `executionAccount`，再核验 Bearer 对应该账号。示例使用 `BusinessAdapter` 完成这些校验。
- POST 的 `Idempotency-Key` 是网关写入申请 ID，也是返回的 `receiptId`。签名覆盖这个键和原始 JSON 字节的 SHA-256 摘要。MCP 客户端的 `request_key` 用来查询网关记录。两种标识由网关关联。
- 在同一 OA 事务中检查当前办理人和版本，锁定工单，变更状态并写入回执。按租户、操作和幂等键查询回执，校验账号、主体、工单和正文摘要一致后返回原结果。幂等冲突返回 409。工单不存在和无访问权限均返回 404。OA 日志保留办理人和意见，响应仅返回合同列出的字段。
- 现有 OA 可以实现本合同接口，也可以加一个 HTTPS 转接层。转接层需将签名确认的执行账号映射到实际 OA 的个人凭据，将网关幂等键传给业务事务，并具备按该键查回执的能力。若厂商接口的写入无法与回执原子提交，超时后应先查单，并由审核人对账确认。

## 使用模拟 OA 验收

参考执行程序用 SQLite 模拟 OA 状态和回执。测试目录、账号及工单数据为示例。启动前准备测试 TLS 证书，为网关与模拟 OA 配置相同的示例断言密钥，并分别注入两名模拟员工的个人凭据。网关目录中的主机名、固定 IPv4 和端口需指向实际测试入口。[模拟工单和凭据引用](examples/oa-work-orders.fixture.json)

```bash
python3 integrations/python/oa_work_order_adapter.py \
  --catalog docs/examples/oa-work-orders.connectors.json \
  --fixture docs/examples/oa-work-orders.fixture.json \
  --database ./oa-fixture.sqlite \
  --cert ./oa-adapter.crt --tls-key ./oa-adapter.key \
  --bind 127.0.0.1 --port 9443
```

部署归档包含上述脚本、模拟数据和接入合同。安装发布制品中的 Python 适配器 Wheel 后，也可用 `emp-mcp-oa-work-order-adapter` 代替启动命令的 `python3 integrations/python/oa_work_order_adapter.py`，参数相同。

在隔离环境验收两名员工分别查询本人和他人的工单，完成一次和退回一次。确认待审批期间 OA 无变更，重复执行返回同一回执。另一次审批期间改变工单版本，检查返回 `STALE`。撤销员工委托后验证旧审批无法继续写入。业务回调的可重复验证命令如下。

```bash
python3 -B -m unittest discover -s integrations/python -p test_oa_work_order_adapter.py -v
```

接入真实 OA 时，需要供应方确认工单编号与状态映射、个人凭据签发方式、办理人权限校验以及幂等回执接口。在授权的 OA 测试环境验收这四项，并使用独立的生产配置发布。
