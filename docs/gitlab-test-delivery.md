# GitLab 测试交付接入

QwenPaw 任务群使用员工工作负载身份调用 GitLab 的现代 MCP 服务。企业网关对每项能力按 GitLab 项目 ID 判断员工授权。提交代码和触发流水线分别进入已有跨服务审批队列。测试适配器使用限定到对应 GitLab 测试项目的执行账号，并核对代码范围、分支、SHA 和回执。

| 能力 | 用途 | 网关授权 |
| --- | --- | --- |
| `read_gitlab_delivery_source` | 读取基准提交、文件版本及最多 10 行源码窗口 | 项目内发起提交的员工 |
| `commit_gitlab_test_change` | 以双版本检查提交单文件变更，创建 `qwenpaw-test/<审批编号>` | 上述员工及独立审批 |
| `start_gitlab_test_pipeline` | 针对群内已提交的精确 SHA 执行测试流水线 | 项目内发起验证的员工及独立审批 |
| `get_gitlab_test_pipeline` | 读取两个作业、实际部署确认、失败原因及制品索引 | 项目内发起验证的员工 |

## 配置测试项目

1. 使用专用测试环境及运行器。将 GitLab 执行账号限定到项目，授权读取文件及部署记录、创建隔离分支和触发流水线。将生产凭据、生产运行器和生产发布工具留在既有发布链路。给 `qwenpaw-test/*` 配置分支保护，将写权限限制为 GitLab 执行账号。员工仍通过独立 GitLab 登录查看和下载制品。
2. 在基准分支配置 `.gitlab-ci.yml`。样例将 API 来源、隔离分支，以及流水线 SHA 与审批 SHA 相等作为启动条件。GitLab 需要允许执行账号设置唯一的 `QWENPAW_TEST_COMMIT` 流水线变量。将样例中的单测和部署脚本实现为项目中的固定脚本。测试作业输出报告，部署作业在单测通过后执行并登记项目的 GitLab 测试环境。使用完整的本地流水线定义和专用测试运行器。 [流水线样例](examples/gitlab-delivery.gitlab-ci.yml)
3. 对正式登记的 `.gitlab-ci.yml` 原始字节取 SHA-256。给测试适配器部署形如以下的项目策略。按实际项目配置基准分支、精确允许修改的源文件、两个作业名称和登记的环境。适配器支持 `test`、`testing` 和 `staging`。在变更流水线定义后复核并更新摘要。

```json
{
  "101": {
    "base_branch": "main",
    "ci_sha256": "<已登记的 .gitlab-ci.yml 的 SHA-256>",
    "files": ["src/pricing.py"],
    "unit_job": "unit_tests",
    "deploy_job": "deploy_test",
    "environment": "test"
  }
}
```

## 部署和授权

1. 将示例的 TEST 系统、连接和操作登记到已有 `EMP_CONNECTORS_FILE`，使用企业地址、固定上游 IP、可信 TLS 证书及独立密钥。示例使用 `EMP_UPSTREAM_GITLAB_DELIVERY_ASSERTION` 签名，使用 `EMP_UPSTREAM_GITLAB_DELIVERY_TOKEN` 将调用限定在网关与适配器之间。GitLab API 密钥由适配器上的 `EMP_GITLAB_API_TOKEN` 持有。将同份测试目录和策略配置到适配器。 [连接器目录](examples/gitlab-delivery.connectors.json) · [预检](production.md#上线前检查连接器目录)
2. 设置 `EMP_GITLAB_ORIGIN` 为 GitLab HTTPS 地址。使用企业私有 CA 时在适配器设置 `EMP_GITLAB_CA_FILE`，并让网关信任适配器证书。以下监听地址示例面向同机代理，跨主机部署时按内网网络配置调整。

   ```bash
   python3 integrations/python/gitlab_delivery_adapter.py \
     --catalog /etc/employee-mcp/connectors.json \
     --policy /etc/employee-mcp/gitlab-delivery-policy.json \
     --cert /etc/employee-mcp/tls/cert.pem \
     --tls-key /etc/employee-mcp/tls/key.pem
   ```

   部署归档附带 GitLab 适配器及其依赖脚本。安装同版 Python 适配器 wheel 后，可用 `emp-mcp-gitlab-delivery-adapter` 执行同一启动命令，参数相同。

3. 在 GitLab MCP 服务中发布项目概要和四项测试交付能力，使用已有测试连接和现代协议地址。按员工、工具和数字项目 ID 发放授权。使用 `EMP_ENABLE_WRITES=true` 及既有写入加密设置。审核人在 **跨服务审批 → 待审核** 核对群里同步的审批编号和原载荷。 [源码读取](examples/gitlab-delivery-source.capability.json) · [代码提交](examples/gitlab-delivery-commit.capability.json) · [触发流水线](examples/gitlab-delivery-pipeline.capability.json) · [查询流水线](examples/gitlab-delivery-status.capability.json)
4. 根据群里的流水线、GitLab 作业及部署回执核对交付。流水线只有在单测、部署均成功，且 GitLab 存在同一 SHA、部署作业和测试环境的成功记录时才通过。Hub 显示制品名和 GitLab 作业下载地址。处理 `UNKNOWN` 时从网关待对账队列按原审批编号核实。提交可以用审批 UUID 对应的测试分支定位，流水线可以用该分支和批准 SHA 定位。 [审批查询与对账](integration.md#查询审批写入和对账状态)

## 模拟验收

```bash
python3 -B -m unittest discover -s integrations/python -p 'test_gitlab*adapter.py'
mvn -B -f backend/pom.xml -Dtest=ConnectorCatalogCheckTest,OperationCatalogTest test
```

模拟覆盖签名授权、GitLab 提交参数、审批 SHA 对应的流水线、单测失败、其他环境部署拒绝、制品回执和 CI 配置变化。真实接入时用企业测试项目重复以上验收，并验证固定流水线中脚本、运行器、制品下载和 GitLab 部署记录。
