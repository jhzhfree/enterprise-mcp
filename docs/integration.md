# 软件接入指南

软件可以作为 **调用方** 使用已发布的 MCP 服务，也可以作为 **能力提供方** 把现有业务接口发布为 MCP 工具。一个系统可以同时承担两种角色。服务菜单中的 **软件接入** 根据部署地址和已启用的协议生成配置示例，Agent 的连接、发现、调用和资产范围在 **访问授权** 中设置。

在 **软件接入 → 下载接入配置** 导出 JSON，或通过管理 API `GET /api/admin/v1/services/{slug}/connection-profile` 读取响应的 `data`。配置包含租户、服务、端点路径、协议版本和认证方式，可在服务发布前交给接入方。OAuth 条目给出签发方、scope 和 DPoP 要求。Agent 凭证由任务环境或凭证管理器另行提供。[接入配置契约](openapi.yaml)

控制台下载的配置使用部署公开源，未配置时使用当前控制台地址。管理 API 在未配置公开源时返回 `origin: null`，接入方通过 `--origin` 或 SDK 的 `origin` 选项指定可达的源。独立项目使用自己租户管理员提供的配置文件。配置已有源时，CLI 核对显式指定的源和进程环境中的端点是否一致。

## Octop 智能体身份

Octop 的工作负载身份模块可给已登记的智能体签发短期访问令牌。部署者将 Octop 的 HTTPS
签发方和公钥地址 `/identity/.well-known/jwks.json` 配置到 `EMP_OAUTH_CONFIG_FILE`。
启用托管登记后，在 **主体与凭证 → 管理身份** 勾选 **登记 Octop 工作负载**，粘贴客户端 ID。
已有部署可以继续在 `clientIds` 配置客户端，并把同一 ID 作为普通外部主体绑定。
在服务中配置发现与调用权限。令牌受众为连接配置中的完整 HTTPS MCP 端点。
Octop 使用 Bearer，适合已批准使用 Bearer 的发行方。[生产认证配置](production.md#实时复核员工工作负载)

Python 客户端通过 `OctopWorkloadAuth` 逐次换证。应用从本地安全存储加载登记对应的私钥，
再提供 RS256 签名函数。以下 `private_key` 为进程内已经加载的客户端私钥。

```python
import jwt
from enterprise_mcp_client import EnterpriseMcpClient, OctopWorkloadAuth

endpoint = "https://mcp.example.com/mcp/acme/procurement/legacy"
authorize = OctopWorkloadAuth(
    issuer="https://octop.example.com/identity",
    client_id=client_id,
    audience=endpoint,
    sign_assertion=lambda claims: jwt.encode(claims, private_key, algorithm="RS256"),
)
client = EnterpriseMcpClient(endpoint, authorize=authorize)
```

企业 CA 可通过两端各自的 `ca_file` 配置。需要立即阻止在途令牌时，先停用
enterprise-mcp 的主体，再撤销 Octop 的登记。签发方仍按租户配置，业务执行账号继续由
已启用的操作和连接授权决定。

## QwenPaw Hub 员工工作负载

在 `EMP_OAUTH_CONFIG_FILE` 中给 QwenPaw 添加独立发行方。已有 Octop 发行方可并列保留。`managedWorkloadPrefix` 缺省沿用 `octop`，QwenPaw 显式设置为 `qwenpaw`。

```json
{
  "tenant": "acme",
  "issuer": "https://hub.example.org/identity",
  "jwksUri": "https://hub.example.org/identity/.well-known/jwks.json",
  "requireDpop": false,
  "clientIds": [],
  "allowManagedWorkloads": true,
  "managedWorkloadPrefix": "qwenpaw",
  "maxTokenSeconds": 60,
  "workloadStatusSecretEnv": "EMP_WORKLOAD_STATUS_QWENPAW"
}
```

部署网关时应用 Flyway V17，以保存完整的 QwenPaw 客户端 ID。网关中的状态查询密钥须与 Hub 的状态密钥一致，网关 JVM 应信任 Hub 的 HTTPS 证书。启用 Modern MCP，然后在 **主体与凭证 → 管理身份** 选择 QwenPaw 发行方，勾选 **登记工作负载**，录入员工企业应用页面的 `qwenpaw-…` 客户端 ID。分别为 Jira 项目或 OA 工单配置授权。OA 写入仍需分配个人账号委托和申请权限，由独立审核人审查。网关逐次核验该员工工作负载的当前状态，移除登记或 Hub 确认员工停用后拒绝后续请求。

[QwenPaw Hub 操作说明](https://github.com/jhzhfree/QwenPaw/blob/feature/qwenpaw-enterprise-delivery/HUB_ENTERPRISE_zh.md) · [Jira 工单查询](#jira-data-center-工单查询) · [OA 工单接入](oa-work-orders.md)

## 选择调用方式

| 场景 | 接入方式 | 连接与凭证 |
|---|---|---|
| 已支持远程 MCP 的 IDE、Agent 框架或应用 | 使用客户端自带的 Streamable HTTP | 复制运行端点。按客户端支持的协议版本和认证能力选择配置。 |
| 自有 Node.js 或 TypeScript 服务 | 内嵌 `EnterpriseMcpClient` | 每个端点和 Agent 身份建立自己的客户端。静态 Bearer 或按请求提供认证头。 |
| Python 服务、数据任务或自动化脚本 | 内嵌 `enterprise_mcp_client` | 使用同一份 JSON 配置，支持 Legacy、Modern 和企业私有 CA。 |
| Java、Go、.NET 等服务 | 使用相应语言的 MCP 客户端，或运行独立 CLI | 优先使用 SDK 的远程 HTTP 传输。无法增加语言依赖时，通过进程 stdin/stdout 交换 JSON。 |
| 独立任务、容器、CI 或传统应用 | 用 `emp-mcp` 或 `emp-mcp-python` 预检和调用 | 运行时注入端点与 Agent 凭证。预检只连接和发现。 |
| 仅支持 stdio 的桌面客户端 | 用 `emp-mcp-stdio` 转发至 Legacy 端点 | 每个子进程固定一个端点和一个 Agent 身份。由启动器注入凭证。 |
| Web、移动端或浏览器扩展 | 经应用服务端调用 MCP | 在服务端做用户身份映射、业务授权与凭证管理。客户端通过应用原有接口请求业务能力。 |
| 内网、隔离区或离线部署 | 在可达的信任区部署 Publisher 及适配器 | 使用内部 HTTPS 域名和受信证书。Node.js 安装包与 Python wheel 可随应用一起离线交付。 |

### 协议和身份

| 端点末段 | 协议 | 交互 |
|---|---|---|
| `/legacy` | 2025-11-25 | 先发 `initialize` 和 `notifications/initialized`，随后调用标准方法。 |
| `/modern` | 2026-07-28 | 启用 Modern 后可用。以 `server/discover` 发现，按请求携带协议、方法和命名能力的标头及协议元数据。 |

两种端点均使用 Streamable HTTP。选用客户端时先核对目标版本的传输、标头和认证支持。Agent 可使用部署允许的 API Key 或适用于该端点的企业 OAuth 访问令牌。若发行方要求 DPoP，调用方须为每个 HTTP 请求签发 proof，按对应端点受众获取访问令牌。管理控制台身份用于配置发布与权限，业务程序使用单独的 Agent 身份。[生产认证配置](production.md)

### 软件内嵌

#### Node.js / TypeScript

Node.js 22.12+ 应用可从源码构建客户端安装包并离线安装。`integrations/node/client.mjs` 也支持直接导入。正式版 `v1.3.0` 随附客户端 0.2.0。[获取正式版安装包](https://github.com/jhzhfree/enterprise-mcp/releases/tag/v1.3.0)

```bash
npm pack ./integrations/node
npm install --offline ./enterprise-mcp-publisher-client-0.3.0.tgz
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

通过 `resolveConnectionProfile(profile, { protocol: 'modern' })` 读取 JSON 配置，返回可传给客户端构造函数的 `endpoint` 与 `protocol`。默认选择 Legacy。Modern 由配置显式声明后可选，凭证仍由应用提供。

短期令牌或 DPoP 可用 `authorize({ endpoint, method, signal })` 提供 `Authorization` 和可选的 `DPoP` 标头。回调由应用接入企业令牌服务，依据每次请求的 URL 和 HTTP 方法签名，并遵守中止信号。网络请求有可配置超时，请求方法可接收 `AbortSignal`。调用方从凭证管理器读取凭证，为各应用和环境独立签发、授权和轮换。

#### Python

使用 Python 3.10 或更高版本。先在构建环境生成 wheel，再将它复制到应用环境离线安装。客户端运行时只使用 Python 标准库。

```bash
python3 -m pip wheel --no-deps --wheel-dir dist ./integrations/python/client
python3 -m pip install --no-index ./dist/enterprise_mcp_publisher_client-0.2.0-py3-none-any.whl
```

在服务的 **软件接入 → 内嵌 Python** 复制对应端点的代码。已有接入配置时，可直接读取配置并选择协议。

```python
import json
import os

from enterprise_mcp_client import EnterpriseMcpClient, resolve_connection_profile

with open("enterprise-mcp-acme-asset-inspection-connection.json", encoding="utf-8") as file:
    connection = resolve_connection_profile(json.load(file), protocol="legacy")
client = EnterpriseMcpClient(**connection, token=os.environ["EMP_AGENT_KEY"])
page = client.list_tools()
print([tool["name"] for tool in page["tools"]])
```

SDK 可分页发现工具、资源、资源模板和提示词，并调用工具、读取资源或渲染提示词。`cursor` 接收服务返回的原始 `nextCursor` 字符串。结果保留 `isError`、`structuredContent` 等 MCP 字段。

私有 CA 通过 `ca_file="/etc/company/publisher-ca.pem"` 加入系统信任，连接仍校验服务端证书及主机名。超时 `timeout` 的单位为秒，适用于网络套接字操作。客户端使用同步 I/O。需短期凭证或 DPoP 时，应用可传入 `authorize(endpoint, method)` 回调，为每次请求从企业凭证系统提供 `Authorization` 和可选的 `DPoP` 标头。

#### Java

Java 可沿用官方 MCP Java SDK 的 Streamable HTTP 客户端，运行时请求定制器注入 Agent 认证头。服务端回归覆盖该 SDK 的 Legacy 和 Modern 交互。[Java 调用与断言示例](../backend/src/test/java/io/enterprisemcp/PublisherFlowTest.java)

### 独立进程与自动化

先发布演示巡检工具，向 Agent 授予 `server_disk_usage` 的发现、调用和 `SERVER-001` 的范围。以下命令在源码根目录运行，`EMP_AGENT_KEY` 由终端或任务的秘密存储注入。

```bash
export EMP_MCP_ENDPOINT=http://127.0.0.1:3000/mcp/acme/asset-inspection/legacy
node integrations/node/cli.mjs check
node integrations/node/cli.mjs list-tools
printf '%s' '{"asset_id":"SERVER-001"}' | node integrations/node/cli.mjs call server_disk_usage
```

安装 Node 包后可直接运行 `emp-mcp`。常规调用将结果写入 stdout，将连接错误写入 stderr，并以非零状态报告失败。使用 `list-tools <cursor>` 续页。Windows 可用同一个 Node 入口，由 PowerShell 或任务运行器传入 JSON。生产远程端点使用 HTTPS。

CI 可用下载的接入配置校验 Agent 能否发现目标工具。若项目使用管理 API 获取未设置 `origin` 的配置，追加 `--origin https://mcp.example.internal`。同时设置 `EMP_MCP_ENDPOINT` 时，它须与配置选中的端点一致。

```bash
emp-mcp check --profile enterprise-mcp-acme-asset-inspection-connection.json \
  --protocol legacy --expect-tool server_disk_usage
```

`check` 在 stdout 输出 JSON 报告。可按 `ok` 和退出码判断成功，按 `stage` 区分 `configuration`、`connection`、`discovery` 和 `tool` 阶段。指定 `--expect-tool` 时会沿游标查询，`checkedPages` 记录已检查页数。预检使用连接和工具发现方法，工具执行由显式的 `call` 命令触发。

已安装 Python 客户端的任务可用 `emp-mcp-python` 或 `python -m enterprise_mcp_client` 运行相同的预检与调用流程。两个 CLI 可复用接入配置、`EMP_AGENT_KEY` 和 JSON 预检报告字段。

```bash
emp-mcp-python check --profile enterprise-mcp-acme-asset-inspection-connection.json \
  --protocol legacy --expect-tool server_disk_usage
printf '%s' '{"asset_id":"SERVER-001"}' | emp-mcp-python call server_disk_usage \
  --profile enterprise-mcp-acme-asset-inspection-connection.json --protocol legacy
```

连接私有 CA 签发的 HTTPS 端点时，可为 Python CLI 传入 `--ca-file /etc/company/publisher-ca.pem`。

HTTP 失败时可查看 `error.httpStatus`、服务返回的 `error.problemCode` 与请求 ID。遇到 401 先核对凭证、令牌受众和 DPoP 要求。403 时检查主体角色或 scope。404 时从管理控制台核对端点、服务启停和 Agent 的连接授权。连接成功但目标能力不可见时，检查服务的活动发布和该 Agent 的发现授权。

### 在 CI 验收完整的发现结果

在 **访问授权 → 授权预检** 核对期望的 Agent 后，点击 **下载发现验收清单**。清单以 JSON 记录四类可发现的能力标识。将它与 **软件接入** 导出的连接配置一起交给接入方。也可以按示例手写清单，四类列表都要填写，无可见能力的类别使用空数组。[发现验收清单示例](examples/inventory.discovery.json)

Node.js 客户端 0.3.0 和 Python 客户端 0.2.0 都支持 `--expect-discovery`。示例将下载的文件分别保存为 `connection.json` 和 `discovery.json`，由 CI 的秘密存储注入 `EMP_AGENT_KEY`。

```bash
emp-mcp check --profile connection.json --expect-discovery discovery.json
emp-mcp-python check --profile connection.json --expect-discovery discovery.json
```

两个命令都使用实际 Agent 凭证连接并分页读取工具、资源、资源模板和提示词。报告按类别在 `differences` 中列出 `missing` 和 `unexpected`，`checkedPages` 记录四类列表的总页数。存在差异时退出码为 1，`stage` 为 `visibility`，`error.code` 为 `DISCOVERY_MISMATCH`。仅核对单个工具时可使用原有的 `--expect-tool`。调用权限和资产范围可继续通过授权预检与受控联调验收。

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

桌面工程还可在子进程参数中添加 `"--profile", "/opt/enterprise-mcp/connection.json"`。中继使用该配置的 Legacy 入口。配置未指定源时可追加 `--origin`。

## 选择业务能力的发布方式

| 业务现状 | 发布方式 | 对接工作 |
|---|---|---|
| 已有 REST/OpenAPI | 直接登记固定 HTTPS 操作 | 选择操作、资产绑定和输出白名单。将只读 GET 导入草稿审核。 |
| 可修改现有软件代码 | 在同一应用内嵌 HTTP 处理器或挂载 WSGI | 复用连接器目录，将操作 key 绑定到原有业务服务与授权逻辑。 |
| 无法修改源码、有厂商 SDK、RPC、IPC 或私有网络 | 在业务网部署独立适配器工程 | 适配器向 Publisher 提供 HTTPS JSON，向业务软件调用受控接口。可独立升级和扩缩容。 |
| 已有 MCP 服务 | 客户端并列配置，或经适配器发布选定能力 | 要纳入统一发布与审计时，适配器固定上游端点、目标能力和权限映射。 |
| 事件驱动或耗时工作流 | 受控提交与状态查询两个操作 | 写入按审批和幂等规则提交任务，状态端点按资产和调用者范围查询结果。 |
| 数据仓库、文件系统或工业软件 | 通过现有业务服务或专用适配器读取 | 把业务对象标识映射为资产，公开经业务授权的固定查询和字段。 |

### 直接登记现有接口

路径型绑定在 `path` 中使用 `{asset}`。查询型绑定使用固定路径和 `assetQuery`，例如 `path=/inventory/assets/disk-usage`、`assetQuery=assetId`。两种方式都把 MCP 工具的必填 `asset_id` 作为授权对象。其他查询参数仍按 `query` 映射。资产查询参数名必须独立，输出中映射的 `asset_id` 须与请求一致。

部署者将连接器 JSON 通过 `EMP_CONNECTORS_FILE` 加载，绑定专用断言密钥。上线前可用 `check-connectors` 离线校验目录与凭证，并检查操作指纹是否变化。只读 OpenAPI 的 `operationId` 与目录 key 一致，声明确切路径及必填字符串资产参数。已有演示环境中可直接导入查询型 OpenAPI，保存后模拟测试、审核、激活和授权。[连接器预检](production.md#上线前检查连接器目录) · [查询型连接器](examples/inventory-query.connectors.json) · [查询型 OpenAPI](examples/inventory-query.openapi.json) · [目录配置](deployment.md#可信后端操作示例)

### 内嵌处理器与独立适配器

Python 3.10+ 业务应用可以离线安装适配器 wheel。适配器与 Publisher 读取同一份连接器目录。应用按操作 key 注册业务函数，一个进程可以提供多个读操作，并使用各操作自己的密钥、资产绑定和查询参数。

```bash
python3 -m pip wheel --no-deps --wheel-dir dist ./integrations/python
python3 -m pip install --no-index ./dist/enterprise_mcp_publisher_adapter-0.2.0-py3-none-any.whl
```

将 `ReadAdapter` 实例作为 WSGI 应用挂载，或在现有 Web 路由中调用 `adapter.response(method, target, assertion, authorization)`，将得到的 HTTP 状态和 JSON 对象写入响应。后者的 `target` 为原请求的路径与查询串，两个凭证参数来自 `X-EMP-Assertion` 和 `Authorization`。

```python
import json

from enterprise_mcp_adapter import ReadAdapter
from inventory_service import read_disk_for_agent


def read_disk(caller, query):
    record = read_disk_for_agent(caller.tenant, caller.subject, caller.asset, query)
    return {"assetId": caller.asset, "disk": record} if record is not None else None


with open("/run/config/connectors.json", encoding="utf-8") as source:
    catalog = json.load(source)
application = ReadAdapter(catalog, {
    "inventory_disk_read": read_disk,
    "inventory_disk_lookup": read_disk,
})
```

回调接收已验证的租户、Agent 和资产，以及登记的 HTTP 查询参数。应用继续调用已有业务权限与数据范围检查，资产不可用时返回 `None`，成功时返回与目录 `output` 映射一致的对象。适配器在进入回调前核对签名、有效期、操作受众、资产、租户和已配置的服务凭证。

独立进程可使用同一份目录启动参考适配器。示例绑定两个读操作，业务查询允许 `acme` 的 `inventory-agent` 访问 `SERVER-001`。

```bash
python3 integrations/python/inventory_adapter.py --catalog /run/config/connectors.json \
  --bind 0.0.0.0 --port 9443 \
  --cert /run/config/adapter.crt --tls-key /run/secrets/adapter.key
```

部署时将适配器的 HTTPS 域名、端口和固定 IPv4 地址写入目录。Publisher 和适配器从秘密存储注入目录引用的同一组密钥及服务凭证。长期运行可将上述 WSGI 应用交给生产 Web 服务，独立适配器的业务函数可调用厂商 SDK、RPC 或私有网络中的既有服务。[双操作连接器示例](examples/inventory-adapter.connectors.json) · [Python 参考适配器](../integrations/python/inventory_adapter.py) · [受控写入](production.md#受控业务写入)

### Jira Data Center 工单查询

Jira 适配器通过 Data Center 的 REST API 和专用只读账号 PAT 查询单张工单，也可列出单个项目中最近更新的工单。企业为该账号授予所需项目的 Browse Projects 权限，并在 Publisher 中按员工工作负载分别授予工具及项目范围。传给工具的 `asset_id` 是 Jira 项目键，`issue_key` 是该项目的工单编号。

分页查询使用独立的 `search_jira_issues` 工具和 `jira_issue_search` 目录项，需要在 Jira 服务的新版本中发布并为对应员工授予项目范围。`start_at` 可省略，默认 `0`，最大 `990`。每页最多 10 条，按更新时间倒序和工单键升序排列；`has_more` 为真时，下一页偏移为本页 `start_at` 加实际返回条数。可选的 `updated_within_days` 仅接受 7、30、90，表示只查最近对应天数更新的工单。翻页时沿用相同时间范围。分页读取的是实时列表，跨页期间的 Jira 更新可能改变顺序。原查询和最近工单工具无需重新配置。

1. 将 Jira 目录示例中的连接、系统和操作合并到部署目录。为适配器登记固定 HTTPS 域名和 IPv4 地址，并在网关与适配器注入 `EMP_UPSTREAM_JIRA_ASSERTION` 及 `EMP_UPSTREAM_JIRA_ADAPTER_TOKEN`。测试和生产各用独立连接、密钥与 Jira 服务账号。[Jira 目录示例](examples/jira-read.connectors.json)
2. 仅在 Jira 适配器设置 `EMP_JIRA_ORIGIN` 和 `EMP_JIRA_API_TOKEN`。Jira 使用上下文路径时填写完整的基础地址，例如 `https://jira.example.internal/tracker`。私有 CA 证书通过 `EMP_JIRA_CA_FILE` 加载。适配器可从源码启动，也可安装 Python 适配器包后调用 `emp-mcp-jira-adapter`。
3. 将示例能力加入新服务的草稿，完成模拟测试、审核和激活。为连接 Octop 的每个员工工作负载授予该服务的连接权、`get_jira_issue` 的发现与调用权，以及对应的 Jira 项目键。工作负载的令牌受众使用该服务的 Modern 端点。[工单工具能力](examples/jira-issue.capability.json)

```sh
python3 integrations/python/jira_adapter.py --catalog /run/config/connectors.json \
  --bind 0.0.0.0 --port 9443 --cert /run/config/tls.crt --tls-key /run/secrets/tls.key
```

用对应员工的 MCP 身份调用 `get_jira_issue`，参数例如 `{"asset_id":"PLAT","issue_key":"PLAT-42"}`。网关按项目授权拦截越界调用。适配器核对签名中的项目、工单前缀和 Jira 实际返回的项目及工单编号。响应固定包含项目、工单编号、标题、状态和类型。授权范围外、工单不存在或已移动至其他项目时返回资源不可用。连接失败、超时、限流和无效响应通过网关返回上游错误；可用请求 ID 在审计中核对服务与连接。

开通列表时，在同一份目录加入 `jira_issue_list`，将 `list_jira_issues` 能力加入服务的新版本并激活，再给员工工作负载授予该工具的发现、调用和项目权限。调用参数例如 `{"asset_id":"PLAT"}`。适配器向 Jira 发出固定项目查询，按更新时间倒序返回最多十条工单。响应包含工单编号、标题、状态、类型和 `has_more`，空项目返回空列表。随后可用工单编号调用 `get_jira_issue`。仅登记单工单操作的现有目录继续可用。[工单列表工具能力](examples/jira-recent-issues.capability.json)

连接器的 `rowOutput` 为只读列表结果登记逐行允许的字段。每个列表在 `output` 指定数组路径，在 `rowOutput` 指定行字段及其相对路径。工具输出契约应为单层数组，每行是仅含已登记标量字段的对象，`maxItems` 上限为十条。网关验证结果中声明的项目键和输出契约。

Modern `tools/list` 的已发现工具在 `_meta.io.enterprisemcp/invocationGranted` 提供当前主体的调用授权。客户端可以据此筛选呈现给模型的工具。运行时调用继续核验连接、工具、项目范围以及适用的执行账号和审批条件。

客户端可在 Modern `tools/list` 的 `params._meta` 设置 `io.enterprisemcp/includeJiraProjectGrants` 为 `true`。对使用固定账号的 `get_jira_issue` 和 `list_jira_issues`，网关在工具 `_meta.io.enterprisemcp/jiraProjectGrants` 返回当前主体获准调用且符合输入约束的项目键。每个工具分别计算范围。该目录读取网关授权，实际访问仍由网关和 Jira 复核。部署沿用现有发布及授权配置。

### 自建 GitLab 项目与合并请求

可发布项目摘要和合并请求列表。网关按员工工作负载和数字项目 ID 授权，适配器调用固定 GitLab 站点并返回允许的字段。[GitLab 部署、工具与授权](gitlab-read.md)

### 同一适配器接入查询与审批写入

自定义 OA 的工单查询、完成与退回可采用独立的 HTTPS 合同，并使用当前员工的 OA 账号执行。[自定义 OA 工单接入](oa-work-orders.md)

`BusinessAdapter` 使用同一份连接器目录注册读回调与审批写入回调。各操作可以使用各自的租户、密钥、服务凭证、资产参数和域名。部署时可把 ERP、OA 和 WMS 分别放在拥有相应权限的进程中，也可在同一受管进程注册多个操作。

```python
from enterprise_mcp_adapter import BusinessAdapter

application = BusinessAdapter(
    catalog,
    reads={"wms_stock_read": read_stock},
    approved_writes={
        "erp_purchase_requisition_create": create_requisition,
        "oa_task_close": close_task,
    },
)
```

写回调接收 `ApprovedWrite`，包含已验证的租户、主体和资产、登记操作、幂等键、原文摘要以及已校验字段范围的 JSON 字段。适配器在回调前核对签名、有效期、服务凭证、资产、幂等键和正文摘要。业务回调继续检查现时授权和业务约束，并由同一业务事务保存业务结果及幂等记录。幂等记录至少按租户、操作和键隔离，并复核主体、资产与摘要。与原记录一致时返回同一回执，发生冲突时可抛出 `WriteConflict`。依赖外部厂商事务时，使用厂商自身的幂等或查单能力解决超时后状态未知的问题。

沿用 `ReadAdapter` 的集成可以继续使用既有接口。混合读写可通过 WSGI 挂载，或在应用路由中调用 `BusinessAdapter.response` 并传入 `idempotency_key`、`content_type` 和原始 `body` 字节。用 `python3 -B -m unittest discover -s integrations/python` 验证接口路由、不同操作的权限边界和模拟业务库的幂等恢复。 [采购配置](examples/procurement.connectors.json) · [OA 与 WMS 配置](examples/oa-wms.connectors.json)

## 查询审批写入和对账状态

调用方可用原来的工作负载凭据，在同一服务端点发送 `resources/read` 请求，URI 为 `emp://write-requests/status?key=<原 request_key>`。Modern 协议将同一 URI 填入 `Mcp-Name`。写入状态查询不创建申请、不占用执行名额，也不访问业务系统。

Publisher 按租户、服务、提交主体和原请求键查找记录，并复核该主体当前能否使用同一写入操作及访问对应资产。服务暂停或授权撤销时，返回资源不可用。结果包含 `id`、`tool`、`asset` 和 `state`。已对账的记录返回 `reconciliation`，取值为 `APPLIED` 或 `NOT_APPLIED`。正常写入的回执在满足当前工具输出契约时返回。审批或对账人员的内部备注保留在管理台。

状态 `APPROVED` 表示可按原审批流程继续执行。状态 `UNKNOWN` 可在审阅人核实业务系统后通过管理台对账。已失去原发布或授权版本的待审批请求返回 `STALE`。调用方可用单独的刷新按钮查询状态。

## 联调前核对 Agent 权限

在服务的 **访问授权** 中加载 Agent，选择 **授权预检**。预检读取活动版本和已保存的授权，列出服务或 Agent 停用、缺少连接授权等情况，并为每项能力给出发现与调用判定。填入计划使用的资产编号，可以核对工具和资源模板的资产授权。

| 判定 | 核对方式 |
|---|---|
| 发现通过，缺少调用授权 | 在该 Agent 的访问授权中核对目标能力的调用或读取勾选项。 |
| 调用通过，缺少发现授权 | 使用已知能力标识调用。需要客户端自动发现时核对发现勾选项。 |
| 需指定资产 / 资产无授权 | 用实际请求的资产编号检查其是否在已保存的范围内。 |
| 操作绑定失效 | 核对已登记操作及其配置，重新验证并发布需要变更的能力。 |
| 缺少写入申请授权 / 可提交审批 | 核对该写入工具的申请权限。申请通过后沿用受控审批与幂等执行流程。 |

控制台可以下载 JSON 报告。管理自动化使用 `GET /api/admin/v1/services/{slug}/grants/{subject}/check?asset=SERVER-001` 获取同样的结果，其中 `asset` 可省略。结果对应返回的发布 ID、激活序号、策略序号和检查时间。预检只读配置。接下来使用实际 Agent 凭证验证协议与认证，再按联调流程核对请求参数及下游结果。[管理 API 契约](openapi.yaml)

## 发布前核对版本影响

在服务的 **发布管理** 打开目标版本的详情、审核、激活或回滚窗口。**发布影响** 比较当前活动版本和目标冻结快照，列出能力变更、字段级原因、目标操作绑定状态和每项能力的已授权 Agent 数量。

| 报告分类 | 例子 |
|---|---|
| 可能中断调用 | 移除能力、增加必填输入、收紧已发布输入约束、移除必填输出或新增旧输出契约未声明的字段。 |
| 需复核 | 变更输入默认值、资源或提示词内容、后端操作绑定，或收紧输出验证与必填要求。 |
| 兼容变更 | 新增独立能力或不带默认值的可选输入。 |

输入检查核对旧请求使用的字段和值。输出检查关注依据旧封闭 Schema 校验结果的客户端，并提示可能拒绝旧返回数据的校验收紧。分析覆盖标量类型、范围、枚举，以及只读列表的行数上限和行字段。涉及业务语义的变更可用适配器和客户端的实际样例联调。

报告的授权数量在同租户、同服务内按能力分别统计启用且具备连接及发现或使用权限的 Agent。激活序号和策略序号标识报告所用的快照。控制台可下载 JSON，管理自动化可通过 `GET /api/admin/v1/services/{slug}/releases/{id}/impact` 获取报告。[管理 API 契约](openapi.yaml)

连接器目录更新后，可在 **发布管理 → 复验活动版本** 用当前目录验证活动快照。模拟测试通过后，新版本连同来源版本和测试证据进入审核，正在编辑的草稿继续保留。自动化可 POST `/api/admin/v1/services/{slug}/releases/revalidate`，传入活动版本 ID、激活序号、新版本号和变更摘要。[目录更新流程](production.md#上线前检查连接器目录) · [管理 API 契约](openapi.yaml)

## 接通后验收

1. 用接入软件的实际端点和 Agent 身份执行发现，确认只返回已授权能力。列表游标按原字符串传递。
2. 调用一个有权资产和一个无权资产，验证后者在触及业务系统前被拒绝。适配器自身也核对请求身份和资产范围。
3. 从审计日志按服务和主体核对调用。区分 HTTP 认证错误、MCP 方法错误和工具返回的 `isError`。排障时记录请求 ID。
4. 撤销授权或凭证并验证下一次调用失效。版本切换后重新发现工具。写请求按原 `request_key` 完成审批与幂等执行，对账后再处理不确定结果。
