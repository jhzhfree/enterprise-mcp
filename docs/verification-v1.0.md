# V1.0.1 发布验收记录

验证日期为 2026-12-03 UTC。环境使用 OpenJDK 21、Spring Boot 4.1.3、Tomcat 11.0.29、MCP Java SDK 2.2.0、MySQL 8.4.13、Node 24 和 Chromium 156。生产容器基于按摘要固定的 Eclipse Temurin Ubuntu Noble 镜像。

| 验收项 | 结果 |
|---|---|
| 单元与 HTTP/MySQL 集成 | 22 项通过，0 失败，0 跳过 |
| Playwright 与生产前端构建 | 3 项浏览器验证通过，TypeScript 和 Vite 构建通过 |
| Legacy 和 Modern | 官方 Java 客户端完成发现、工具调用、资源及提示词操作。Modern 路由头与请求不匹配时返回协议错误 |
| 企业凭证 | 独立签名的测试访问令牌能按租户、scope 和受众访问。错误受众、发行方、类型、过期令牌和被停用主体均被拒绝 |
| DPoP | 在同一主库的第二个实例上拒绝 proof 重放。Bearer 降级以及错误的方法、地址、令牌哈希和证明密钥均被拒绝 |
| 业务写入 | 用独立审核人批准模拟维护工单。在并发提交时只发送一次。结果未知时拒绝重发，并记录外部对账。过期策略下的批准失效 |
| 原版迁移 | 从 `8ba8ab12497a036a2413f702c4285f4a274dffc1` 真实启动 V0.1，迁移 V3 和 V4 后继续用原凭证读取原快照与 REST 结果 |
| 容器和 TLS | HTTPS 主入口及 MySQL `VERIFY_IDENTITY` 正常。生产容器以 UID/GID `10001` 和只读根文件系统启动。Prometheus 可在独立管理端读取 |
| 故障和恢复 | 停止隔离 MySQL 时 `livez` 仍通过，`readyz` 及新 MCP 调用返回 503。数据库恢复后重新就绪。逻辑备份恢复到另一数据库后成功读取相同发布、Agent 授权、资源及激活审计 |
| 契约和依赖 | OpenAPI 3.1 校验通过。npm audit 返回 0 个已知漏洞。前端 SBOM 覆盖锁文件中全部 106 个依赖。Trivy 0.77.0 在 Java 运行时 SBOM 和应用镜像 OS 包扫描中未报告 HIGH 或 CRITICAL |

## 双实例容量测量

| 项目 | 实测 |
|---|---:|
| 时长 | 60 秒 |
| 请求 | 6,000 |
| 吞吐 | 99.99 请求/秒 |
| 错误 | 0 |
| P50 / P95 / P99 | 5.08 / 24.23 / 63.11 ms |

两个生产配置的应用容器共用一套通过 TLS 连接的 MySQL。负载为两个实例间交替发送的 HTTPS Legacy `resources/read`，每次执行认证、活动发布及授权查询和审计写入。客户端持续重用有效 TLS 连接，统计完整请求往返。运行环境 CPU 配额为 4 核。上述数据适用于本次短时模拟读取，目标环境的 30 分钟容量、真实业务时延、可用性与灾备 RPO/RTO 需按生产拓扑验收。

## 复现

```bash
EMP_UI_TEST=1 PLAYWRIGHT_CHROMIUM_EXECUTABLE=/usr/bin/chromium ./scripts/verify
EMP_UPGRADE_REF=8ba8ab12497a036a2413f702c4285f4a274dffc1 EMP_LOAD_SECONDS=60 ./scripts/verify-release
./scripts/package-release
```

已验证 OAuth/DPoP、协议核心方法及模拟工单。客户授权服务器、真实业务连接器及其幂等查询能力需在接入时验证。Modern 订阅、多轮输入、任务扩展及外部生产部署属于后续范围。[生产部署与验收条件](production.md)
