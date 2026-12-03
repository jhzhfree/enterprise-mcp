# Enterprise MCP Publisher

企业 MCP 服务发布管理平台。开发者将预登记业务操作、静态资料和提示词配置成 MCP 服务，审核人批准冻结的候选版本，Agent 凭独立凭证和明确的数据范围访问活动版本。控制面、运行面和审计使用同一 MySQL 主库。

本仓库交付 **V0.1 只读验证版**，含 Vue 控制台、Java 服务和可重复的模拟资产巡检测试。适用的协议为 MCP 2025-11-25 Legacy Streamable HTTP。外部 IdP、业务写入和 Modern 协议属于后续交付。

## 从零启动

需要 **JDK 21、Maven 3.9、Node.js 22.12+、Python 3、Docker Compose v2**。

```bash
./scripts/dev
```

脚本启动 MySQL 8.4，按锁文件安装 Vue 依赖，构建前端和可执行 JAR，执行 Flyway 迁移并以前台进程启动应用。默认监听本机端口 `3000`，数据库监听本机 `33306`。可用 `EMP_PORT` 和 `EMP_DB_PORT` 更换端口。数据库端口发布为 loopback，演示 JDBC 参数仅用于本地容器。

访问本机控制台 `http://127.0.0.1:3000/`。开发脚本将随机生成的本地管理凭证写入 `.local/operators.json`，文件权限为 `0600`。选用 `acme` 租户里的 `author`、`reviewer` 或 `auditor` 对应的 `secret` 字段登录。使用不同身份测试职责分离；控制台会话仅保存在浏览器内存中。重新运行脚本复用本地配置和 MySQL 数据卷。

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

## 自动验证

```bash
./scripts/verify
```

该命令使用独立的临时 MySQL 容器与随机凭证，执行前端类型检查、生产构建、Flyway 迁移和后端集成测试。集成测试通过官方 MCP Java SDK 与运行中的服务交互。临时数据库在测试完成后删除。

运行浏览器端到端验证时，先安装 Playwright Chromium，或使用本机已安装的 Chromium。测试会启动打包后的 JAR，完成真实控制台审批、Agent 调用、审计和凭证撤销。

```bash
npm --prefix frontend ci
(cd frontend && npx playwright install chromium)
EMP_UI_TEST=1 ./scripts/verify
```

使用已安装的 Chromium 时，将 `PLAYWRIGHT_CHROMIUM_EXECUTABLE` 设置为浏览器可执行文件的绝对路径。已有应用与测试数据库分离，可同时运行。

## 文档

- [V1.1 设计与实现范围](docs/enterprise_mcp_design_v1.1.md)
- [管理 API 的 OpenAPI 契约](docs/openapi.yaml)
- [部署配置与连接器契约](docs/deployment.md)
- [验收结果与生产发布门槛](docs/verification.md)
