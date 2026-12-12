# 自建 GitLab 只读接入

服务可发布四个独立只读工具。项目摘要返回项目名称、路径、默认分支和归档状态。列表按更新时间倒序读取合并请求元数据，详情补充源分支、目标分支和草稿状态。流水线按编号倒序返回流水线 ID、引用、状态和更新时间。资产 ID 使用 GitLab 数字项目 ID，以字符串保存。合并请求的授权以目标项目为准，源项目可以是该项目的 fork。

## 部署与发布

1. 将 [GitLab 连接器示例](examples/gitlab-read.connectors.json) 加入网关目录，设置租户、运行环境以及适配器的 HTTPS 域名和固定 IPv4。对部署在内网的适配器显式允许私有地址。测试环境和生产环境使用独立连接和凭证。
2. 网关和适配器都注入 `EMP_UPSTREAM_GITLAB_ASSERTION` 与 `EMP_UPSTREAM_GITLAB_ADAPTER_TOKEN`。专用上游凭证 `EMP_GITLAB_API_TOKEN` 只注入适配器。使用 GitLab 服务账号的 `read_api` 令牌，并将 GitLab 项目成员权限限制在该服务所需的项目。设置固定 `EMP_GITLAB_ORIGIN`，可带自建 GitLab 的上下文路径。使用企业 CA 时设置 `EMP_GITLAB_CA_FILE`。
3. 启动适配器。按常规发布流程激活 [项目摘要](examples/gitlab-project.capability.json) 和 [合并请求列表](examples/gitlab-merge-requests.capability.json)。可以单独发布 [合并请求详情](examples/gitlab-merge-request.capability.json) 和 [流水线列表](examples/gitlab-pipelines.capability.json)。仅包含 M126 两项操作的旧目录可以继续运行。启用 Modern MCP，向员工的专家工作负载授予服务连接权。按工具分别授予发现与调用，并为每个工具逐项设置 `allowedAssets`。服务账号是上游执行账号，网关按当前员工的工作负载和项目授权决定可发起哪些读取。

```sh
python3 integrations/python/gitlab_adapter.py \
  --catalog /etc/enterprise-mcp/connectors.json \
  --bind 0.0.0.0 --port 9443 \
  --cert /run/tls/cert.pem --tls-key /run/tls/key.pem
```

## 调用接口与授权

| 工具 | MCP 参数 |
| --- | --- |
| `get_gitlab_project` | `{"asset_id":"101"}` |
| `list_gitlab_merge_requests` | `{"asset_id":"101","state":"opened","page":1}`。状态可用 `opened`、`merged`、`closed`、`all`。页码范围 1 至 100，每页最多 10 条。 |
| `get_gitlab_merge_request` | `{"asset_id":"101","iid":"11"}`。`iid` 是目标项目内的合并请求编号。 |
| `list_gitlab_pipelines` | `{"asset_id":"101","status":"failed","ref":"main","page":1}`。状态和引用均可省略。引用使用精确的 ASCII 分支名或标签，页码范围 1 至 100，每页最多 10 条。 |

Modern `tools/list` 可用 `_meta.io.enterprisemcp/includeGitLabProjectGrants=true` 读取当前主体在各 GitLab 工具上的项目授权。返回字段为 `_meta.io.enterprisemcp/gitlabProjectGrants`，项目发现不访问 GitLab API。请求读取时，网关再次检查当前授权，再通过签名断言绑定指定资产。适配器校验上游项目 ID 或合并请求的目标项目 ID，再投影允许字段。未授权或资源不可用返回通用的不可用响应。连接或响应异常走上游错误路径。

回归验收建议使用两个只拥有部分不重叠项目的员工。检查逐工具授权、跨员工访问、暂停上游、移除专家登记及翻阅合并请求。浏览器原站访问按 GitLab 自己的登录和项目权限执行。
