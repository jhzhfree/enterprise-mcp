# 生产部署

## 获取与验证

下载与目标架构匹配的 GitHub Release 文件，并在同一目录验证 SHA-256。Linux 容器归档可由 Docker 直接加载。

```sh
sha256sum --check SHA256SUMS
docker load -i enterprise-mcp-image-linux-amd64-1.3.1.tar.gz
tar -xzf enterprise-mcp-deployment-1.3.1.tar.gz
cp deploy/publisher.env.example publisher.env
```

`BUILD-METADATA` 记录构建版本、Git 提交、镜像标识与客户端安装包名。SHA-256 清单覆盖源码 ZIP 和 Node.js 客户端。前端 SBOM 保留所有锁定的构建与运行依赖，包括平台可选包。生产部署使用受信任的证书和目标私有网络。镜像以 UID/GID `10001:10001` 运行。部署时给该用户对配置与密钥文件的最小读权限，目录以只读方式挂载。

## 配置并启动

1. 在 `publisher.env` 填入实际公开 HTTPS Origin、容器网络和挂载目录。默认使用 SQLite，数据库文件为 `/var/lib/enterprise-mcp/enterprise-mcp.db`，由 Compose 的 `publisher-data` 卷持久化。使用 MySQL 时设置 `EMP_DB_URL` 和 `EMP_DB_USER`。现有 MySQL 部署升级时，继续使用原 JDBC URL 和凭证。生产 MySQL 使用 `sslMode=VERIFY_IDENTITY` 和 UTC 连接时区，并由 JVM 信任签发数据库证书的 CA。
2. 将 PEM 证书和私钥放在配置目录的 `tls.crt` 与 `tls.key`。证书匹配 `EMP_PUBLIC_ORIGIN` 的主机名。组织 CA 可用 `EMP_JAVA_OPTIONS` 指向挂载的公共 CA 信任库。
3. 在秘密目录创建 `EMP_KEY_PEPPER` 文件。Pepper 为 base64url 编码的 32 字节随机值，各运行实例使用相同值。使用 MySQL 时同时提供 `EMP_DB_PASSWORD`。启用写入时提供独立的 `EMP_WRITE_DATA_KEY`，并纳入备份与灾备恢复。
4. 创建租户并预置管理身份。连接器和 OAuth 配置采用挂载后容器内路径。空值表示相应功能未启用。API Key 通道通过 `EMP_ADMIN_API_KEYS_ENABLED`、`EMP_MCP_API_KEYS_ENABLED` 显式开启。生产默认使用企业身份，启用 API Key 时应限定网络和凭证签发权限。
5. 启动后检查主 HTTPS 端口的 `/livez`、`/readyz`，再使用管理身份验证 `/api/admin/v1/session`，使用获授权的 Agent 验证目标 MCP 服务。管理端口默认仅在容器 loopback 监听，提供 `/actuator/prometheus`。如接入集群采集器，通过私有网络绑定和访问控制开放采集。

```sh
docker compose --env-file publisher.env -f deploy/compose.yaml up -d
```

生产预检要求应用启用 HTTPS，管理端口独立，演示模块关闭。MySQL 启用证书主机名验证并独立配置凭证，SQLite 使用持久化文件。对外发布者负责入口 ACL、域名、并发限额以及企业证书的签发和轮换。SQLite 使用单实例与本地可写卷，容器用户需要对文件所在目录有写权限以维护 WAL。多实例部署共用 MySQL 主库。

### 上线前检查连接器目录

当前源码构建的 Publisher 支持 `check-connectors`。运行模式只读取目录和秘密绑定，可在新部署启动前用于本地、容器或 CI。校验采用正式启动时的目标地址、资产绑定、请求映射和凭证规则。

```sh
java -jar enterprise-mcp.jar check-connectors \
  --catalog=connectors.json --secrets-dir=./publisher-secrets \
  --baseline=connectors-current.json > connectors-report.json
```

也可由 Compose 复用实际配置路径和秘密挂载。

```sh
docker compose --env-file publisher.env -f deploy/compose.yaml run --rm --no-deps publisher check-connectors
```

省略选项时会读取 `EMP_CONNECTORS_FILE`、`EMP_ENABLE_WRITES` 和可用的 `/run/secrets`。连接器凭证可通过进程环境或秘密目录提供。用 `--writes=true` 或 `--writes=false` 预演候选写入开关，必要时用 `--baseline-writes` 指定基准开关。

命令输出 JSON，`issues` 给出有问题的目录、从 1 开始的条目编号和原因。校验失败时退出码为 1。比对时，候选目录校验当前秘密绑定，基准目录按定义计算指纹。`changes` 标出新增、移除和指纹改变的操作及租户范围。

将成功生成的完整候选报告上传到 **后端操作 → 检查目录影响**。系统核对当前租户的活动发布，列出受影响的服务、版本、工具和资源模板。报告包含当前绑定状态，也覆盖拥有活动发布的停用服务。可直接打开对应服务安排重新审核。[发布影响检查](integration.md#发布前核对版本影响)

部署自动化可使用管理身份将同一份报告 POST 到 `/api/admin/v1/operations/impact`。按 `nextCursor` 续查直至返回 `null`。即使当前页无受影响的服务，也可能还有后续页。每页按请求当时的活动发布核对，结果记录受影响服务的激活序号。[管理 API 契约](openapi.yaml)

目标连接器目录加载后，配置开发者可在服务的 **发布管理 → 复验活动版本** 输入新版本号和变更摘要。Publisher 对活动快照重新绑定操作并运行模拟测试，同时保留当前草稿。通过后进入独立审核和激活流程。模拟测试失败时可查看具体能力和错误码。涉及能力输入输出或资产绑定变化时，在草稿中调整能力配置后发布。[接入验收](integration.md#发布前核对版本影响)

### 登记业务系统与连接

`EMP_CONNECTORS_FILE` 支持包含 `systems`、`connections` 和 `operations` 的 JSON 对象。业务系统属于单个租户。每条连接登记系统标识、`TEST` 或 `PRODUCTION` 环境、固定 HTTPS 入口、固定 IPv4 和专用凭据引用。用连接的唯一 `key` 为每条操作填写 `connection` 字段。操作继续声明业务路由、输入输出映射和审批方式。旧数组目录继续可用，已有操作也能直接放入新对象的 `operations` 数组。[ERP 测试与生产示例](examples/erp-environments.connectors.json)

为 ERP 测试、生产分别创建账套和固定服务账号，分配各自的断言密钥与账号凭据。每个 Python 适配器继续使用该环境的独立操作数组，操作键与网关登记一致。发布指纹记录操作目标和账号引用。修改某条连接的环境、目标或账号引用时，使用 `check-connectors` 核对该连接关联的发布，再完成复验、审核和激活。各网关实例应部署同一份目录和对应秘密。绑定操作仍按独立的服务、Agent 和资产授权调用。

审核人员可在 **后端操作 → 业务系统连接** 停用或恢复连接。停用后，MCP 发现隐藏关联能力，新的业务调用被拒绝，同一租户的其他连接继续运行。已进入执行的申请保留原连接和对账入口，尚未执行的申请在状态刷新时显示失效，恢复后使用新申请。控制台和 `GET /api/admin/v1/business-connections` 提供当前连接状态，`PUT /api/admin/v1/business-connections/{key}/state` 使用 `expectedEpoch` 防止覆盖其他审核人的操作。[管理 API 契约](openapi.yaml)

审计按连接标识筛选 `CONNECTION_SUSPEND`、`CONNECTION_ENABLE` 和 `MCP_CONNECTION`。调用事件可通过请求 ID 与服务、工具及审批事件关联。预检仅校验本地配置和秘密绑定，账套、服务账号、真实连通性及幂等执行需要在授权环境验收。

Jira Data Center 连接通过只读适配器提供按项目授权的工单查询。除了网关目录和共享断言凭据，将 Jira 服务账号 PAT 单独挂载到适配器。上线前分别验收获准项目、跨项目拒绝、连接停用和 Jira 故障恢复。[Jira Data Center 接入](integration.md#jira-data-center-工单查询)

### 预配员工账号委托

给目标连接设置 `accountMode` 为 `EMPLOYEE_DELEGATION`，分配独立的 `employeeCredentialPrefix`，并让工具操作引用该连接。固定账号继续使用其原有连接。员工模式使用按人登记的工作负载 JWT、服务和资产授权，以及该连接的当前个人委托。部署人员将企业业务系统发放的个人凭据置于连接专用秘密命名空间。示例在测试连接中使用 `EMP_UPSTREAM_DELEGATED_ERP_TEST_` 前缀。[员工采购连接示例](examples/erp-employee.connectors.json)

为每位员工的已登记 Octop 客户端绑定一个 Agent 主体，并按业务用途授予工具和资产。审核人员对同一连接和主体使用 `PUT /api/admin/v1/business-connections/{key}/employee-accounts/{subject}` 建立委托。以下请求体以预先存在的测试账号为例。

```json
{
  "issuer": "https://octop.example.com/identity",
  "clientId": "octop-aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  "account": "ERP_ALICE",
  "credentialRef": "EMP_UPSTREAM_DELEGATED_ERP_TEST_ALICE",
  "assets": ["CC-OPS"],
  "expiresAt": "2027-06-30T00:00:00Z"
}
```

`GET` 读取当前委托及其 `id`。续期、改范围或更换账号时，`PUT` 同时传入现有 `id` 作为 `expectedId`。使用 `DELETE` 并传入 `?expectedId=<id>` 可撤权。每次更新及重授都会生成新授权版本，原已提交且尚未执行的审批失效。审核详情显示此次执行账号，审计通过请求 ID 关联 `MCP_EXECUTION_ACCOUNT` 与审批事件。撤权前已认领且外部结果不确定的申请继续按原账号对账。[管理 API 契约](openapi.yaml)

使用 Python 适配器处理预配固定令牌时，在该环境的操作数组为操作配置 `employeeCredentialEnvs`，例如 `{"ERP_ALICE":"EMP_UPSTREAM_DELEGATED_ERP_TEST_ALICE"}`。适配器核对签名中的 `executionAccount` 和对应的 Bearer，再把账号交给业务处理器。直接接入 ERP HTTPS API 时，部署方验收 ERP 自身如何核对个人令牌、资产及写入范围。

### 员工自助授权与自动续期

将 `EMP_EMPLOYEE_OAUTH_FILE` 指向托管目录，为需要员工本人授权的连接配置 ERP OAuth。每条记录动作固定到一个租户和连接。测试与生产使用独立客户端及秘密引用。该模式沿用实时工作负载复核。审核人员仍应先按账号及资产分配委托，并省略 `credentialRef`。启用员工授权的连接始终使用 ERP 发放的个人令牌。[ERP OAuth 配置示例](examples/erp-employee-oauth.json)

ERP 接入使用 HTTPS 授权码、S256 PKCE、`client_secret_post` 换证、`refresh_token` 续期及带 `token_type_hint=refresh_token` 的撤权接口。令牌响应包含 `access_token`、`token_type`、`expires_in` 和可用于续期的 `refresh_token`，可另外返回 `refresh_token_expires_in`。账号资料接口以访问令牌鉴权，返回已经批准的稳定账号标识，例如 `{"account":"ERP_ALICE"}`。ERP 必须登记配置中的 Octop 回跳地址及申请的业务和离线访问范围。

员工从 **企业助手 → 采购申请 → 个人 ERP 授权** 前往 ERP 授权。回跳后 Octop 按登录员工换取工作负载凭据，连接网关的同一 Modern 服务。网关校验一次性的回跳状态、PKCE、服务、员工及账号，并加密保存令牌。最接近到期的一次实际工具调用会在许可期限内自动续期，同一份审批可继续办理。员工授权的有效期限受 ERP 刷新授权和审核人员设定的委托期限共同约束。重新授权会产生新的版本，旧审批需重新提交。

服务端调用 `POST /mcp/{tenant}/{service}/modern/employee-delegation` 时使用对应 Modern MCP 端点的令牌受众。请求包含已授权的 `tool` 和 `action`，支持 `STATUS`、`START`、`COMPLETE` 和 `REVOKE`。仅 `COMPLETE` 传入回跳的 `state` 和 `code`。响应仅包含授权状态、账号和相应的过期时间、授权地址或 ERP 撤销确认结果。启用 Octop 自助授权入口前，网关须已提供该接口。

员工撤销授权时，网关在同一数据库事务中停用本地凭据并创建 ERP 撤权任务。审核人员撤销或替换已有的个人账号委托时也会创建任务。审批提交会重新检查授权，执行前撤销的审批需要重新发起。已经发送到 ERP 的写入按回执对账。

`providerRevocation` 返回 ERP 撤权进度。`PENDING` 表示后台正在尝试，员工暂时无法重新授权，避免 ERP 撤销同一账号刚发放的新令牌。`CONFIRMED` 表示 ERP 返回确认。`ATTENTION` 表示无法恢复原凭据，或 24 小时内未能取得确认。Octop 会提示员工联系管理员。

审核员和审计员可打开控制台的 **ERP 撤权**，按连接、员工主体和状态查询本租户的记录。详情展示 ERP 账号、授权版本、最近处理结果及重试时间，并可跳转至对应的审计事件。审核员在 ERP 侧确认原授权撤销后，可为需要核对的记录登记工单号或回执号。控制台将这类结果标为 **已登记人工核对**。系统另记 `EMPLOYEE_OAUTH_ERP_RECONCILE` 审计，保留登记人、时间和请求编号。人工核对只登记外部证据，员工的本地授权维持撤销状态。网关升级时应用 V14 迁移，历史任务继续可查，升级前的最近尝试信息显示为未记录。[管理 API](openapi.yaml)

网关重启后会从数据库继续处理待撤权任务。任务加密保留刷新令牌，以原授权的配置绑定为准，确认或到达重试时限后清除密文。确认前应保留原配置和数据密钥。ERP 撤权接口需支持重复请求，包括已撤回的令牌。ERP 拒绝刷新、有效期限届满或账号校验不符时，员工需要重新授权。对于目前使用预配令牌的连接，可为员工授权安排独立连接并将工具重新发布到对应的服务，旧申请保留原执行和对账范围。

### 实时复核员工工作负载

在 Octop 启用企业微信通讯录权限核验，为每位员工登记其本人拥有的智能体工作负载。生成一个独立的 base64url 编码 32 字节随机秘密，通过 Octop 的 `OCTOP_WORKLOAD_STATUS_SECRET_FILE` 挂载，并在 enterprise-mcp 中将对应秘密注入 `EMP_WORKLOAD_STATUS_OCTOP`。在该 Octop 签发方的 `EMP_OAUTH_CONFIG_FILE` 条目中加入 `"workloadStatusSecretEnv": "EMP_WORKLOAD_STATUS_OCTOP"`。网关通过受信 HTTPS 访问同一签发方下的 `/v1/workloads/{clientId}/policy`。

部署者可为该签发方开启 `"allowManagedWorkloads": true`。之后配置开发者进入 **主体与凭证 → 管理身份**，选择 Octop 签发方，勾选 **登记 Octop 工作负载**，填入 Octop 显示的客户端 ID，点击 **绑定身份**。网关确认客户端有效后记录 `WORKLOAD_ADMIT`。后续登记直接生效，可以对同一 Agent 的已有绑定补做登记。已授权工具、项目和账号在各服务与连接的授权流程中配置。

应用 Flyway V16 后，**管理身份 → 已登记的 Octop 工作负载** 列出该 Agent 的登记。可从记录选择 **解除登记**。网关记录 `WORKLOAD_UNBIND`，并拒绝该绑定已签发令牌的后续请求。升级前的托管绑定继续有效，初次显示为 **升级前登记**。知道其客户端 ID 时，可为处于启用状态的客户端重新登记，补齐签发方和客户端 ID。旧版外部身份表单继续支持按签发方和外部主体解除绑定。[管理 API](openapi.yaml)

已配置的 `clientIds` 和普通的外部身份绑定仍可使用。无需保留静态客户端的签发方可把 `clientIds` 设为空数组。只有明确勾选登记的绑定才会获得这项能力。网关要求绑定的 Agent 处于启用状态，并校验目标 MCP 受众、签名和实时工作负载版本。

以下签发方条目使用后台登记，并允许 Octop 使用 Bearer 连接。

```json
{
  "tenant": "acme",
  "issuer": "https://octop.example.com/identity",
  "jwksUri": "https://octop.example.com/identity/.well-known/jwks.json",
  "clientIds": [],
  "requireDpop": false,
  "workloadStatusSecretEnv": "EMP_WORKLOAD_STATUS_OCTOP",
  "allowManagedWorkloads": true
}
```

员工离开目录、被禁用或其客户端被吊销时，实时身份检查会拒绝后续业务调用。网关在后台使用同一身份服务的 `/v1/workloads/{clientId}/revocation-state` 核对仍持有 ERP 凭据的委托。明确撤权、工作负载版本变化或本地委托到期都会触发本地凭据清除和 ERP 撤权任务。目录过期、HTTP 错误和旧版身份服务的返回只会留待再次核验。重新入职或启用后，工作负载版本变化的委托须由审核人员重新授权，再由员工完成 ERP 授权。旧版本审批仍按原授权版本校验。

上线时先升级 Octop，使身份服务提供撤权确认接口，再升级网关并应用 V13 迁移。网关会继续核对升级前已保存的员工 ERP 委托。整理客户端白名单时，先在 Octop 吊销客户端并等待撤权完成，再移除白名单条目。可以通过 `EMPLOYEE_OAUTH_POLICY_REVOKE` 审计查询撤权原因，并按请求编号跟踪后续的 `EMPLOYEE_OAUTH_ERP_REVOKE` 处理结果。

网关从 Octop 实时取得启用状态和目录版本，既验证新令牌也验证尚在有效期内的令牌。企业微信目录同步确认成员停用或移除后，网关拒绝该成员的 MCP 调用，亦拒绝批准或执行其尚未执行的员工委托写入。目录失去时效或状态服务超时会阻止受影响的调用。其他签发方可继续沿用现有 JWT 配置。

恢复成员后，审核人员以原有委托 ID 重新登记员工账号。新的委托版本只用于新申请。已进入外部执行的操作继续依据原业务账号和请求标识对账。启用实时复核前已登记的员工委托同样需要重新登记，确保委托绑定到当前目录版本。

## 企业身份提供方

`EMP_OAUTH_CONFIG_FILE` 指向仅由部署者维护的 JSON 文件。每个发行方绑定一个租户。网关接受该发行方允许的 `clientIds`，以及为启用托管登记的 Octop 签发方在后台登记的工作负载。

```json
[
  {
    "tenant": "acme",
    "issuer": "https://idp.example.com/realms/acme",
    "jwksUri": "https://idp.example.com/realms/acme/protocol/openid-connect/certs",
    "clientIds": ["emp-console", "emp-agent"],
    "maxTokenSeconds": 900,
    "requireDpop": false
  }
]
```

`jwksFile` 绝对路径是 `jwksUri` 的替代来源，提供公共 JWKS。IdP 需签发符合 RFC 9068 的 RS256 `at+jwt`。部署在授权服务器一侧配置受众，将管理令牌指向 `<origin>/api/admin/v1`、scope 设为 `emp:admin`。为每个 MCP 端点配置完整的 HTTPS 受众与 `mcp:access` scope。管理与运行面的主体角色分别验证。

对于管理身份，初始化文件的 operator 可设置 `externalIssuer` 与 `externalSubject`，也可绑定初始化 API Key。管理角色仍由受控文件中的 `AUTHOR`、`REVIEWER`、`AUDITOR` 决定。Agent 绑定在控制台 **主体与凭证 → 管理身份** 或管理 API 中完成。停用阻止该主体的新认证，恢复会重新启用未过期且仍绑定的凭证。

DPoP 由调用方生成 ES256 proof。当启用 `requireDpop` 时，该发行方所有客户端都需要使用 DPoP。控制台表单支持外部管理 Bearer 或启用的管理 API Key。需要 DPoP 的管理调用使用能够按 HTTP 请求签名的客户端。将浏览器管理与强制 DPoP Agent 配置在不同的信任发行方时，可视部署需要登记到同一租户。

## 受控业务写入

基线连接器的路径、固定目标和结果投影规则见本地设计文档。开启 `EMP_ENABLE_WRITES=true` 前，应对受信后端验证独立数据授权、可信签名和可查询的幂等执行记录。为写入定义增加 `"mode": "APPROVED_WRITE"` 与 `body` 显式映射。例如 `{"note":"note"}` 表示将已验证同名业务参数投影到请求体。资产编号可用 `{asset}` 路径占位符或 `assetQuery` 绑定。写入使用已登记的固定 POST 并要求 `request_key`。

`EMP_WRITE_APPROVAL_TTL_SECONDS` 控制本网关中新建写入申请的审批有效期，默认 `900` 秒，允许 `60` 到 `86400` 秒。所有网关实例应使用同一值并重启生效。截止时间随申请写入台账，已有申请继续使用保存的时间，重复提交同一请求键也继续使用原截止时间。有效期适用于新申请的待审核和已批准阶段。执行中和对账阶段沿用各自的处理规则。

平台发送 `Idempotency-Key` 并在签名断言中增加 `operationId`。业务接收方核对两者一致，对同一键加唯一约束并校验请求语义。数据库提交后，业务系统仍可能因响应丢失而无法确认调用结果。已经认领的请求由审核人与下游对账，发布回滚只切换快照。

## 升级、备份与故障

- 上线前在副本数据库验证 Flyway。SQLite 从 V20 创建新库，MySQL 沿用已有的 V1 至 V20 迁移历史。升级前完成备份并留出回退窗口。多实例 MySQL 部署按滚动计划升级，应用运行期间始终连接主库进行权限和状态判断。允许关闭自动 Flyway 后由部署流程预先迁移。
- V1.2.0 的 Flyway V5 为审计表构建请求 ID 和时间索引。升级演练应按实际审计数据量记录索引构建时间和磁盘占用。
- V1.3.0 的 Flyway V6 为跨服务审批队列创建租户、状态和序号索引。升级前可以用 `EMP_UPGRADE_REF=v1.2.0 ./scripts/verify-release` 演练上一正式版的升级和恢复。
- Flyway V7 可为测试报告记录来源版本。它保留原有的草稿报告和发布证据。可用 `EMP_UPGRADE_REF=v1.3.0 ./scripts/verify-release` 演练从 V6 迁移、备份恢复及连接器变更后的复验。
- Flyway V8 增加连接启停状态，并为新申请记录连接标识和启停版本。原有申请沿用旧绑定。所有网关实例升级完成后启用多环境目录和启停操作。
- Flyway V9 新增员工委托目录和审批账号记录。所有网关实例升级完成后再发布员工委托工具，并按测试账套验证个人凭据和撤权。
- Flyway V10 为员工委托保存工作负载目录版本。先升级所有参与通讯录同步的 Octop 实例并完成一次同步，验证状态端点后再为相应的网关签发方启用实时复核。
- Flyway V11 新增加密员工 OAuth 凭据和一次性授权挑战。所有网关实例升级完成后再启用 `EMP_EMPLOYEE_OAUTH_FILE`，并限制对 `EMP_WRITE_DATA_KEY` 的读权限及备份范围。
- 对 SQLite 使用 `sqlite3` 的 `.backup` 或 Online Backup API 获取在线备份。离线备份先停止应用，再备份整个数据卷。恢复时先核对文件完整性、权限、活动版本和审计记录。
- 对 MySQL 使用一致性备份，例如由 DBA 使用受控连接执行带 `--single-transaction --no-tablespaces --set-gtid-purged=OFF` 的逻辑导出，附带恢复策略和备份校验。恢复到专用数据库后核对权限、活动版本、审核及审计记录。
- 灾备恢复先保持写入开关关闭。保留与数据对应的 workflow 加密密钥、Key pepper、连接器配置及可信根。结合外部系统记录复核审批、已经认领的请求及备份时点后的业务副作用，再按运营流程恢复写入。
- 业务 HTTP 与指标端区分。监控请求成功数、数据源连接池、readiness、`emp_mcp_actions_seconds` 与下游失败码。指标标签只使用系统动作和结果码。审计与写入台账需按组织政策备份、限制访问与归档。
- V1.0 的标准验收脚本使用隔离数据库和临时证书验证升级、故障拒绝与逻辑恢复。自定义 SLA 及具体外部系统上线由部署团队根据验收结果批准。`./scripts/verify-release` 可用于复测。

[MCP 授权规范](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization) · [RFC 9068](https://www.rfc-editor.org/rfc/rfc9068) · [RFC 9449](https://www.rfc-editor.org/rfc/rfc9449) · [连接器字段定义](deployment.md)

## 采购 ERP 写入接入

采购操作使用 `APPROVED_WRITE`。部署者以企业 ERP 测试接口的地址、证书和凭据
配置采购连接，按已授予的成本中心发布能力。配置示例展示金额分位、数量、物料号、
员工引用和回执字段的映射。 [采购连接示例](examples/procurement.connectors.json) · [采购发布能力](examples/procurement.capability.json)

ERP 接收方使用服务凭证及签名断言共同核验租户、调用主体、成本中心和操作。
签名中的 `bodySha256` 是最终 POST 正文字节的 SHA-256 小写十六进制值。
`operationId` 必须等于 `Idempotency-Key`。ERP 在同一事务内保存幂等键、
请求摘要和回执，重复请求返回已保存回执，摘要变化则拒绝。
Python 接收端可通过 `BusinessAdapter` 绑定写回调，并在业务层复核成本中心、物料、金额和实际执行账号。已有路由也可直接复用 `verify_write_assertion`。 [混合读写接入](integration.md#同一适配器接入查询与审批写入)

MCP 工具错误在 `structuredContent.code` 中给出机器可读状态。
已有写入记录时还提供 `structuredContent.write_request_id`。原错误文本继续供人工排查。
执行方使用原请求键恢复已批准写入。结果未知时通过 ERP 台账对账。

提交方可按原请求键刷新审批、受理和对账结果。对账结论可确认实际写入是否发生。已经丢失的回执仍需到 ERP 账套查询。 [只读状态接口](integration.md#查询审批写入和对账状态)

`EMP_DEMO=true` 提供仅用于隔离验收的采购服务。生产部署使用企业 ERP 接口配置，
并使用企业实际审核人、成本中心和受理回执进行验收。
