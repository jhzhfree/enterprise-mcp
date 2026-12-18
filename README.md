# Enterprise MCP Publisher

企业 MCP 服务发布管理平台。开发者将预登记业务操作、静态资料和提示词配置成 MCP 服务，审核人批准冻结的候选版本，Agent 凭独立凭证和明确的数据范围访问活动版本。控制面、运行面和审计共用一个数据库，默认使用持久化 SQLite，支持 MySQL 8.4。

**V1.3.0** 提供可下载的接入配置、Node.js / TypeScript 客户端、授权预检、发布影响分析和跨服务审批工作台。Agent 可通过 Legacy 2025-11-25 或 Modern 2026-07-28 接入，使用部署启用的 API Key 或 OAuth / DPoP。[正式版本](https://github.com/jhzhfree/enterprise-mcp/releases/tag/v1.3.0) · [生产部署](docs/production.md)

1.3.1 交付候选包增加 GitLab 项目查询和测试交付适配器，保留现有协议、配置和审批流程。 [1.3.1 发布说明](docs/releases/v1.3.1.md)

## 从零启动

需要 **JDK 21、Maven 3.9、Node.js 22.12+、Python 3.10+**。由开发脚本启动本地 MySQL 时，还需要 Docker Compose v2。

```bash
./scripts/dev
```

脚本按锁文件安装 Vue 依赖，构建前端和可执行 JAR，执行 Flyway 迁移并以前台进程启动应用。应用默认监听本机端口 `3000`，数据保存在 `.local/enterprise-mcp.db`，可用 `EMP_PORT` 更改应用端口。

访问本机控制台 `http://127.0.0.1:3000/`。开发脚本将随机生成的本地管理凭证写入 `.local/operators.json`，文件权限为 `0600`。选用 `acme` 租户里的 `author`、`reviewer` 或 `auditor` 对应的 `secret` 字段登录。使用不同身份测试职责分离，控制台会话仅保存在浏览器内存中。重新运行脚本复用数据库文件和本地配置。运行 `EMP_DATABASE=mysql ./scripts/dev` 可继续使用本地 MySQL 数据卷，默认数据库端口为 `33306`，可用 `EMP_DB_PORT` 更改。[数据库配置](docs/deployment.md#本地验证)

```bash
curl --fail --silent http://127.0.0.1:3000/readyz
```

## 在控制台验收一次发布

1. 使用 `author` 创建服务，例如标识 `asset-inspection`。在 **能力草稿** 插入巡检示例，保存并运行模拟测试。示例覆盖 Tool、静态 Resource、ResourceTemplate 和 Prompt。
2. 在 **发布管理** 冻结测试通过的候选并填写变更摘要。切换到 `reviewer`，打开候选，查看快照、变更和测试证据并批准。切回 `author` 激活版本。
3. 在 **主体与凭证** 创建 Agent，签发一次性显示的 API Key。在服务 **访问授权** 中加载该 Agent，允许连接，勾选 `server_disk_usage` 的发现和调用权限，添加资产 `SERVER-001`。
4. 从 **概览** 获取 MCP 端点。用下方的客户端示例读取资产，随后在 **审计日志** 按服务标识查询调用结果。撤销凭证或访问授权后重新调用，可验证实时失效。
5. 发布第二个版本后，`reviewer` 可回滚到历史版本，或停用服务。回滚沿用当前授权和停用状态。

演示 Agent 通过 `Authorization: Bearer <API Key>` 认证。示例从环境读取已授权的 Agent Key，先初始化，再发现和调用工具。

```bash
export EMP_MCP_ENDPOINT=http://127.0.0.1:3000/mcp/acme/asset-inspection/legacy
read -rs EMP_AGENT_KEY
export EMP_AGENT_KEY
node scripts/agent-example.mjs SERVER-001
unset EMP_AGENT_KEY
```

若要在本机启用 Modern 端点和维护工单样例，使用 `EMP_MODERN_ENABLED=true EMP_ENABLE_WRITES=true ./scripts/dev`。通过 **能力草稿 → 加入维护工单示例** 配置工具，向 Agent 单独授予申请写入权限。Agent 首次调用提交申请，审核人在 **跨服务审批** 或服务内的 **业务审批** 查看并批准。Agent 用同一 `request_key` 和参数重新调用，由平台认领一次业务写入。[审批工作台使用说明](docs/deployment.md#跨服务审批)

在 **能力草稿 → 导入 OpenAPI** 上传模拟库存契约，预览匹配的工具和输出字段。选择条目加入草稿后，可沿用上述保存、测试和发布步骤。[库存契约](docs/examples/inventory.openapi.json) · [导入规则](docs/deployment.md#从-openapi-导入工具草稿)

在 **审计日志** 中按主体、服务、动作、结果和 UTC 时间范围查询。打开事件可查看发布 ID、目标和请求 ID，并追踪同一请求的事件。**导出 JSON** 保存当前筛选匹配的证据。[审计使用说明](docs/deployment.md#检索和导出审计)

## 接入其他软件

在服务的 **软件接入** 页选择原生 MCP、内嵌 Node.js/TypeScript 或 Python、独立 CLI 或 stdio 桌面宿主。已有 REST 接口可直接登记按路径或查询参数接收资产编号的操作。业务软件也可用 Python 只读适配器复用连接器目录，在现有应用中挂载 WSGI 或部署独立 HTTPS 进程。[接入方式与可运行示例](docs/integration.md)

**下载接入配置** 可将协议、端点和部署启用的认证方式交给应用或 CI。使用 `emp-mcp check --profile <文件> --expect-tool <工具名>` 检查连接和工具发现，Agent 凭证由运行环境提供。[接入预检说明](docs/integration.md#独立进程与自动化)

在 **访问授权 → 授权预检** 核对已保存的连接、发现、调用、资产和写入申请权限，并可下载本次结果。[授权预检说明](docs/integration.md#联调前核对-agent-权限)

下载 **发现验收清单** 后，Node.js 和 Python CLI 可用 `check --expect-discovery` 核对实际 Agent 在运行面可见的工具、资源、资源模板和提示词。CI 可根据报告区分缺失与多出的能力。[发现验收说明](docs/integration.md#在-ci-验收完整的发现结果)

在 **发布管理** 查看目标版本的契约风险、操作绑定状态和已授权 Agent 数量，并可下载发布影响报告。[版本影响说明](docs/integration.md#发布前核对版本影响)

部署侧可用 `check-connectors` 离线检查连接器目录、秘密绑定及操作指纹变化，再在 **后端操作 → 检查目录影响** 上传报告，定位当前租户受影响的活动发布。[连接器预检](docs/production.md#上线前检查连接器目录)

## 自动验证

```bash
./scripts/verify
```

该命令使用临时 SQLite 文件与随机凭证，执行前端类型检查、生产构建、Flyway 迁移和后端集成测试，并验证服务重启后仍能读到发布版本、授权和审计。Java SDK、Node.js 和 Python 客户端、CLI 和 stdio 中继连接运行中的测试服务，适配器测试校验签名与业务授权。使用 `EMP_DATABASE=mysql ./scripts/verify` 可通过隔离的 MySQL 8.4 容器运行同一套集成测试。临时数据库在测试完成后删除。

运行浏览器端到端验证时，先安装 Playwright Chromium，或使用本机已安装的 Chromium。测试会启动打包后的 JAR，完成真实控制台审批、Agent 调用、审计和凭证撤销。

```bash
npm --prefix frontend ci
(cd frontend && npx playwright install chromium)
EMP_UI_TEST=1 ./scripts/verify
```

使用已安装的 Chromium 时，将 `PLAYWRIGHT_CHROMIUM_EXECUTABLE` 设置为浏览器可执行文件的绝对路径。已有应用与测试数据库分离，可同时运行。

生产容器验证复用已构建的 JAR，启动隔离的 HTTPS Publisher、独立 HTTPS 适配器和启用 TLS 的数据库，验证真实下游调用并演练数据库断开及备份恢复。

```bash
EMP_LOAD_SECONDS=60 ./scripts/verify-release
./scripts/package-release
```

指定 `EMP_UPGRADE_REF=v1.3.0` 可演练从正式版升级，并核对已发布的能力、授权和 REST 绑定。打包命令使用 Python 的 `pip` 与 `venv`，输出 JAR、容器、部署文件、源码 ZIP、Node.js 安装包、Python 客户端和适配器 wheel、SBOM 和 SHA-256 清单。

## 文档

- [V1.2 产品设计](docs/enterprise_mcp_design_v1.2.md)
- [管理 API 的 OpenAPI 契约](docs/openapi.yaml)
- [生产部署与运维](docs/production.md)
- [V1.0 验收结果](docs/verification-v1.0.md)
- [V0.1 实现基线](docs/enterprise_mcp_design_v1.1.md)
