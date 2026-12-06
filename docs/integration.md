# 软件接入指南

软件可以作为 **调用方** 使用已发布的 MCP 服务，也可以作为 **能力提供方** 把现有业务接口发布为 MCP 工具。一个系统可以同时承担两种角色。服务菜单中的 **软件接入** 根据部署地址和已启用的协议生成配置示例，Agent 的连接、发现、调用和资产范围在 **访问授权** 中设置。

## 选择调用方式

| 场景 | 接入方式 | 连接与凭证 |
|---|---|---|
| 已支持远程 MCP 的 IDE、Agent 框架或应用 | 使用客户端自带的 Streamable HTTP | 复制运行端点。按客户端支持的协议版本和认证能力选择配置。 |
| 自有 Node.js 或 TypeScript 服务 | 内嵌 `EnterpriseMcpClient` | 每个端点和 Agent 身份建立自己的客户端。静态 Bearer 或按请求提供认证头。 |
| Java、Python、Go、.NET 等服务 | 使用相应语言的 MCP 客户端，或运行独立 CLI | 优先使用 SDK 的远程 HTTP 传输。无法增加语言依赖时，通过进程 stdin/stdout 交换 JSON。 |
| 独立任务、容器、CI 或传统应用 | 用 `emp-mcp` CLI 预检和调用 | 运行时注入端点与 Agent 凭证。预检只连接和发现。 |
| 仅支持 stdio 的桌面客户端 | 用 `emp-mcp-stdio` 转发至 Legacy 端点 | 每个子进程固定一个端点和一个 Agent 身份。由启动器注入凭证。 |
| Web、移动端或浏览器扩展 | 经应用服务端调用 MCP | 在服务端做用户身份映射、业务授权与凭证管理。客户端通过应用原有接口请求业务能力。 |
| 内网、隔离区或离线部署 | 在可达的信任区部署 Publisher 及适配器 | 使用内部 HTTPS 域名和受信证书。Node 包可从源码打包后随应用一起交付。 |

### 协议和身份

| 端点末段 | 协议 | 交互 |
|---|---|---|
| `/legacy` | 2025-11-25 | 先发 `initialize` 和 `notifications/initialized`，随后调用标准方法。 |
| `/modern` | 2026-07-28 | 启用 Modern 后可用。以 `server/discover` 发现，按请求携带协议、方法和命名能力的标头及协议元数据。 |

两种端点均使用 Streamable HTTP。选用客户端时先核对目标版本的传输、标头和认证支持。Agent 可使用部署允许的 API Key 或适用于该端点的企业 OAuth 访问令牌。若发行方要求 DPoP，调用方须为每个 HTTP 请求签发 proof，按对应端点受众获取访问令牌。管理控制台身份用于配置发布与权限，业务程序使用单独的 Agent 身份。[生产认证配置](production.md)

### 软件内嵌

从源码构建可离线安装的 Node.js 22.12+ 包。直接从源码目录运行时也可以导入 `integrations/node/client.mjs`。

```bash
npm pack ./integrations/node
npm install ./enterprise-mcp-publisher-client-0.1.0.tgz
```

```typescript
import { EnterpriseMcpClient } from '@enterprise-mcp-publisher/client'

const endpoint = process.env.EMP_MCP_ENDPOINT
const token = process.env.EMP_AGENT_KEY
if (!endpoint || !token) throw new Error('Configure the MCP endpoint and Agent credential')
const client = new EnterpriseMcpClient({ endpoint, token })
let cursor: string | undefined
do {
  const page = await client.listTools({ cursor })
  console.log(page.tools.map(tool => tool.name))
  cursor = page.nextCursor ?? undefined
} while (cursor)
```

可用方法包括 `connect`、`listTools`、`callTool`、`listResources`、`listResourceTemplates`、`readResource`、`listPrompts` 和 `getPrompt`。实例按端点推断协议，也可通过 `protocol` 指定反向代理别名对应的版本。列表保留原始字符串游标，工具调用返回 MCP 的 `isError` 和结构化结果。

短期令牌或 DPoP 可用 `authorize({ endpoint, method, signal })` 提供 `Authorization` 和可选的 `DPoP` 标头。回调由应用接入企业令牌服务，依据每次请求的 URL 和 HTTP 方法签名，并遵守中止信号。网络请求有可配置超时，请求方法可接收 `AbortSignal`。调用方从凭证管理器读取凭证，为各应用和环境独立签发、授权和轮换。

Java 可沿用官方 MCP Java SDK 的 Streamable HTTP 客户端，运行时请求定制器注入 Agent 认证头。服务端回归覆盖该 SDK 的 Legacy 和 Modern 交互。[Java 调用与断言示例](../backend/src/test/java/io/enterprisemcp/PublisherFlowTest.java)

### 独立进程与自动化

先发布演示巡检工具，向 Agent 授予 `server_disk_usage` 的发现、调用和 `SERVER-001` 的范围。以下命令在源码根目录运行，`EMP_AGENT_KEY` 由终端或任务的秘密存储注入。

```bash
export EMP_MCP_ENDPOINT=http://127.0.0.1:3000/mcp/acme/asset-inspection/legacy
node integrations/node/cli.mjs check
node integrations/node/cli.mjs list-tools
printf '%s' '{"asset_id":"SERVER-001"}' | node integrations/node/cli.mjs call server_disk_usage
```

安装 Node 包后可直接运行 `emp-mcp`。CLI 把结果写入 stdout，连接错误写入 stderr，失败返回非零状态。使用 `list-tools <cursor>` 续页。Windows 可用同一个 Node 入口，由 PowerShell 或任务运行器传入 JSON。生产远程端点使用 HTTPS。

### stdio 桌面宿主

在支持 `mcpServers` 配置的宿主中，可将 **软件接入 → 仅支持 stdio 的客户端** 生成的配置作为起点。根据宿主版本调整键名和路径。能继承环境变量的宿主从启动环境获取 `EMP_AGENT_KEY`。宿主隔离环境时，由受控脚本从本地凭证存储注入。

```json
{
  "mcpServers": {
    "asset-inspection": {
      "command": "node",
      "args": ["/opt/enterprise-mcp/integrations/node/stdio.mjs"],
      "env": {
        "EMP_MCP_ENDPOINT": "https://mcp.example.internal/mcp/acme/asset-inspection/legacy"
      }
    }
  }
}
```

中继把标准 JSON-RPC 消息发送至同一 Legacy 端点，保留请求标识和通知语义。适合支持 2025-11-25 的本地宿主。要求 DPoP 或 Modern 的接入使用相应原生客户端或服务端 SDK。

## 选择业务能力的发布方式

| 业务现状 | 发布方式 | 对接工作 |
|---|---|---|
| 已有 REST/OpenAPI | 直接登记固定 HTTPS 操作 | 选择操作、资产绑定和输出白名单。将只读 GET 导入草稿审核。 |
| 可修改现有软件代码 | 在同一应用内嵌 HTTP 处理器 | 处理器核验平台断言，调用原有业务服务与授权逻辑。 |
| 无法修改源码、有厂商 SDK、RPC、IPC 或私有网络 | 在业务网部署独立适配器工程 | 适配器向 Publisher 提供 HTTPS JSON，向业务软件调用受控接口。可独立升级和扩缩容。 |
| 已有 MCP 服务 | 客户端并列配置，或经适配器发布选定能力 | 要纳入统一发布与审计时，适配器固定上游端点、目标能力和权限映射。 |
| 事件驱动或耗时工作流 | 受控提交与状态查询两个操作 | 写入按审批和幂等规则提交任务，状态端点按资产和调用者范围查询结果。 |
| 数据仓库、文件系统或工业软件 | 通过现有业务服务或专用适配器读取 | 把业务对象标识映射为资产，公开经业务授权的固定查询和字段。 |

### 直接登记现有接口

路径型绑定在 `path` 中使用 `{asset}`。查询型绑定使用固定路径和 `assetQuery`，例如 `path=/inventory/assets/disk-usage`、`assetQuery=assetId`。两种方式都把 MCP 工具的必填 `asset_id` 作为授权对象。其他查询参数仍按 `query` 映射。资产查询参数名必须独立，输出中映射的 `asset_id` 须与请求一致。

部署者将连接器 JSON 通过 `EMP_CONNECTORS_FILE` 加载，绑定专用断言密钥。只读 OpenAPI 的 `operationId` 与目录 key 一致，声明确切路径及必填字符串资产参数。已有演示环境中可直接导入查询型 OpenAPI，保存后模拟测试、审核、激活和授权。[查询型连接器](examples/inventory-query.connectors.json) · [查询型 OpenAPI](examples/inventory-query.openapi.json) · [目录配置](deployment.md#可信后端操作示例)

### 内嵌处理器与独立适配器

Python 参考适配器同时展示两种用法。内嵌到已有 Web 路由时调用 `inventory_response(target, assertion, key, lookup)`，将自己的业务查询作为 `lookup`，用返回的 HTTP 状态和 JSON 对象应答。独立运行时使用脚本自带的 HTTP 监听器。演示查询只允许 `acme` 的 `inventory-agent` 访问 `SERVER-001`。业务接入时将这一映射替换为原有权限查询。

```bash
python3 integrations/python/inventory_adapter.py --bind 0.0.0.0 --port 9443 \
  --cert /run/config/adapter.crt --tls-key /run/secrets/adapter.key
```

部署时为适配器分配可达的受信 HTTPS 域名，将实际端口、域名和固定 IPv4 地址写入连接器配置。双方从秘密存储注入同一个 `EMP_UPSTREAM_INVENTORY_ASSERTION`。适配器校验 `X-EMP-Assertion` 的签名、有效期、操作受众和资产，再检查租户及提交主体的业务授权。同步部署可复用这一契约接入其他语言和框架。异步写入遵循审批台账及下游幂等规则。[Python 参考适配器](../integrations/python/inventory_adapter.py) · [受控写入](production.md#受控业务写入)

## 接通后验收

1. 用接入软件的实际端点和 Agent 身份执行发现，确认只返回已授权能力。列表游标按原字符串传递。
2. 调用一个有权资产和一个无权资产，验证后者在触及业务系统前被拒绝。适配器自身也核对请求身份和资产范围。
3. 从审计日志按服务和主体核对调用。区分 HTTP 认证错误、MCP 方法错误和工具返回的 `isError`。排障时记录请求 ID。
4. 撤销授权或凭证并验证下一次调用失效。版本切换后重新发现工具。写请求按原 `request_key` 完成审批与幂等执行，对账后再处理不确定结果。
