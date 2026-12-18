# 本地配置与只读连接器

正式发布的 TLS、身份、审批写入、升级与运维约定见 [生产部署](production.md)。

## 从 OpenAPI 导入工具草稿

配置开发者在服务的 **能力草稿 → 导入 OpenAPI** 选择 OpenAPI 3.0 或 3.1 JSON 文件，预览方法、路径、操作标识及可导入的 Schema。核对字段和样例后选择条目并加入草稿，再保存、运行模拟测试和提交发布审核。多个条目可同时选择，已有同名工具会保留。[模拟库存示例](examples/inventory.openapi.json)

| 项目 | 导入契约 |
|---|---|
| 绑定 | `operationId` 使用本租户已登记的只读操作键。仅导入 GET，路径须匹配已登记路由，允许资产参数使用不同名称。运行仍使用登记的固定目标和授权。 |
| 请求 | 目录指定的资产路径参数或 `assetQuery` 参数映射为必填的 `asset_id`。其他查询参数使用登记的映射，其中必填项须提供标量 `example`、`default` 或 `enum` 供模拟测试。 |
| 响应 | 使用 HTTP `200` 的 `application/json` 对象 Schema。按登记的 JSON Pointer 投影标量字段，包含用于核对资产的 `asset_id`。 |
| 引用 | 支持原文件内的 `components` 组件引用，限制解析深度。远程、动态或循环引用会被拒绝。 |
| 限额 | 文档限 256 KiB，最多 100 个路径和 100 个操作，预览结果限 512 KiB。兼容现有平面标量 Schema 约束。 |

预览使用已登记的测试样例校验映射。在 UI 中加入后，草稿编辑器保留可编辑的输入、输出和样例。API 调用方可将预览返回的 `tool` 送入现有草稿保存接口，带上预期草稿版本。使用发布候选、审核和激活流程使配置生效。[管理 API](openapi.yaml)

## 本地验证

`scripts/dev` 在 loopback 启动应用，并在 `.local/` 保存 SQLite 数据库、API Key pepper 和两个模拟租户的管理 Key。停止并重新运行脚本时复用同一个数据库文件。

在装有 Docker Compose 的开发环境中，运行 `EMP_DATABASE=mysql ./scripts/dev` 启动本地 MySQL 8.4。数据库只向 loopback 开放，沿用原来的 `enterprise-mcp-dev` Compose 项目和数据卷。可用以下命令暂停本地 MySQL。

```bash
export COMPOSE_PROJECT_NAME=enterprise-mcp-dev
docker compose --env-file .local/database.env stop database
```

保留 `.local/database.env` 中的 pepper，并与数据库文件或 MySQL 数据卷一同备份。更换 pepper 会使现有凭证失效。真实管理 key 应由受控设施提供，测试管理身份和凭证仅限模拟数据。

## 应用输入

| 环境变量 | 含义 |
|---|---|
| `EMP_DB_URL` | 直接运行 JAR 时默认 `jdbc:sqlite:enterprise-mcp.db`，文件位于进程工作目录。可指定 `jdbc:sqlite:/path/to/enterprise-mcp.db`，或指定 `jdbc:mysql://…`。生产 MySQL 使用 `sslMode=VERIFY_IDENTITY` 和 UTC 连接时区 |
| `EMP_DB_USER`、`EMP_DB_PASSWORD` | MySQL 连接凭证，通过部署环境注入。SQLite 通过数据库目录权限控制访问 |
| `EMP_KEY_PEPPER` | base64url 编码的 32 字节随机值，供凭证摘要和列表 cursor 签名使用 |
| `EMP_BOOTSTRAP_FILE` | 可选 JSON 文件。格式为 `[{slug,name,operators:[{slug,name,role,secret,expiresAt}]}]`。只初始化租户与管理身份；同 ID 重启不覆盖存量策略或撤销时间 |
| `EMP_CONNECTORS_FILE` | 可选 JSON 文件。仅由可信部署者维护，格式如下 |
| `EMP_MCP_ORIGIN` | 唯一允许的浏览器 Origin。缺省拒绝带 Origin 的 MCP 请求 |
| `EMP_BIND`、`EMP_PORT` | 应用监听地址与端口，默认 `127.0.0.1`、`3000` |
| `EMP_DEMO` | 缺省 `false`。为 `true` 时启动 loopback 模拟库存并登记演示操作 |

构建 JAR 使用 `npm --prefix frontend ci && npm --prefix frontend run build` 与 `mvn -f backend/pom.xml -Dmaven.test.skip=true clean package`。应用启动健康检查为 `/livez` 和 `/readyz`，后者包含数据库探测。发布到非本机前需由入口终止 TLS 或配置 Spring Boot TLS，通过资产访问策略限制到内部网络及受信客户端。须给管理路由和运行路由配置适合其访问范围的入口、并发及速率限制。演示脚本和凭证不得直接用于业务部署。

## 可信后端操作示例

```json
[
  {
    "key": "inventory_disk_read",
    "title": "资产磁盘查询",
    "tenants": ["acme"],
    "origin": "https://inventory.example.internal",
    "pinnedIpv4": "10.42.0.12",
    "allowPrivate": true,
    "path": "/inventory/assets/{asset}/disk",
    "query": {"includeTmpfs": "include_tmpfs"},
    "output": {
      "asset_id": "/assetId",
      "mount": "/disk/mount",
      "usage_percent": "/disk/usedPercent"
    },
    "assertionKeyEnv": "EMP_UPSTREAM_INVENTORY_ASSERTION",
    "credentialEnv": "EMP_UPSTREAM_INVENTORY_TOKEN",
    "timeoutMs": 1500,
    "fixture": {"assetId":"SERVER-001","disk":{"mount":"/","usedPercent":68}}
  }
]
```

部署者用实际 HTTPS 域名、批准的目标地址及虚拟样例替换示例值。IPv4 地址由客户端固定使用，而 TLS 仍验证登记域名。客户端不依赖运行时 DNS 解析，内网地址还须显式开启 `allowPrivate` 并经基础设施出站 ACL 核准。拒绝 loopback、链路本地、组播等地址。使用本地测试时由内置模拟目录提供受控 loopback 操作。

`path` 可用一个 `{asset}` 段接收 `asset_id`，也可用固定路径和 `assetQuery` 将授权后的资产编号写入指定查询参数。其他查询参数由可信目录映射。`output` 使用逐字段 JSON Pointer 投影结果，只读列表的行字段通过 `rowOutput` 指定相对路径。接口返回与请求一致的资产编号及经授权的数据。变更登记定义会改变指纹，受影响的活动能力将停止发现和调用直至发布新版本。[查询型登记示例](examples/inventory-query.connectors.json) · [列表登记示例](examples/jira-read.connectors.json)

`assertionKeyEnv` 绑定同下游共享的 base64url 32 字节密钥，`credentialEnv` 可选并绑定独立服务凭证。请求的 `X-EMP-Assertion` 为 `base64url(JSON).base64url(HMAC-SHA256)`。签名输入为 ASCII/UTF-8 字符串 `upstream:` 加第一个段，JSON 字段为 `tenant,subject,audience,asset,issuedAt,expiresAt`。时间单位是 Unix 秒，有效期 15 秒，`audience` 是登记操作 key。下游须核对 MAC、时间、操作、资产与主体数据范围。审批写入额外核对 `operationId` 与 `Idempotency-Key` 的一致性及 `bodySha256` 与 POST 原文的一致性，并由下游持久化去重记录。`body` 的外部字段名保留原大小写，可映射 `amountMinor` 等厂商字段。 [适配器接入指南](integration.md#内嵌处理器与独立适配器) · [生产写入约定](production.md#受控业务写入)

## 检索和导出审计

管理身份可组合使用服务、主体、动作、结果代码、目标、请求 ID、发布 ID 和时间范围筛选本租户事件。时间字段使用 UTC，包含开始时刻并排除结束时刻。打开事件详情，选择 **查询同一请求** 可跟踪该请求的授权和执行结果。

**导出 JSON** 使用最近一次成功查询的筛选条件。每份文件最多包含 1,000 条事件，并记录租户、导出人、导出时间、筛选条件及导出请求 ID。还有更早的匹配事件时，控制台提供 **导出更早事件**。每次导出在审计日志中记录一条 `AUDIT_EXPORT`，目标字段记录导出的条数，`PARTIAL` 表示本次结果后还有下一页。

API 使用 `GET /api/admin/v1/audit` 查询，使用 `GET /api/admin/v1/audit/export` 取得导出数据。续页传入上一页返回的 `nextCursor` 作为 `before`，复用原筛选条件。控制台下载文件对应导出响应的 `data` 字段。[管理 API 契约](openapi.yaml)

## 跨服务审批

审核人在 **跨服务审批** 查看本租户的写入申请。**待审核** 列出未过期的申请。**待对账** 列出结果不确定的申请，包括执行已满 30 秒的请求。可输入完整的服务标识缩小范围。打开申请可核对参数并作出审批决定，或记录外部执行结果与证据。

API 使用 `GET /api/admin/v1/write-queue`，必填 `queue=REVIEW` 或 `queue=RECONCILE`，可选 `service` 精确筛选。响应包含服务标识和请求摘要。每页默认 50 条，最多 100 条。续页使用原筛选条件，并将 `nextCursor` 原样传为 `before`。[管理 API 契约](openapi.yaml)

## 运维边界

验证版在启动时执行 Flyway 迁移，业务授权查询依赖主库。迁移回滚和线上版本回滚是两个操作。前者需在升级前验证兼容性、备份和恢复，后者仅切换已有服务快照。部署多个实例时应使用同一配置目录及 pepper、主库和一致的可信时间源。操作目录中变更同一 key 可能导致旧实例仍持有原目录；涉及出站目标变更时先停用受影响服务，再统一部署和重审候选。

审计保留在应用数据库，生产前需配置备份、留存、划分读权限与容量告警。凭证泄露时立即撤销 Agent Key，再签发新 key。可使用 `REVIEWER` 应急停用服务，恢复前核对活动版本、目录和租户授权。
