# qData 脱敏规则与白名单对照记录

本轮替换项目现有脱敏规则库、脱敏白名单业务区域，保留导航。视觉依据为用户提供的九张截图；交互及数据依据为授权源页面和交付脚本。没有向来源系统提交新增、修改、删除或启停。

## 来源证据与真实数据

来源页面为 `https://pro-demo.qdata.tech/dg/safety/desensitizationRules` 和 `https://pro-demo.qdata.tech/dg/safety/whitelist`。REA 页面证据分别为 `ev_365144efb6155cb9cec0c9aa778bc02f4666065fffdce84f9aef11908d9b0e9c`、`ev_580daf3b733e62dd3736869ebcf96027943e6e3d5171629250eead7f7274b2c6`。九个页面及直接依赖脚本均成功静态解析，父证据为 `ev_bd5ecb005851751350d2c93709fe916ac968a18cdeadca0cae3d90210d649b0c`，59,959 字节、15,711 个 AST 节点，仍有 2,762 处静态语义未知。页面观察仅覆盖附着窗口，静态分析不等于执行来源后台算法。

逐条刷新读取 52 条规则详情，业务配置与 0234 已迁入的规则完全一致，复用原规则和不可变版本，不重复建立。启用 7 条、禁用 45 条的来源状态保留。

对全部 52 个 `listByRuleId` 逐条核验，来源规则 20 有 14 条敏感记录、规则 22 有 11 条，其余 50 个为零。此前只采样到的空列表不代表所有规则均为空。0235 依照这些明确接口返回的来源身份核实资产、字段、分类及原始内容摘要，补入已迁入 25 条清单的真实 `rule_id`，不按规则名称或分类名称猜测。绑定同时推进技术修订 0→1，来源业务与审计事实保持，之后的维护、解绑和墓碑不会被迁移重放覆盖。

白名单有三条，分别为测站编码、测站精确位置、高精度空间坐标；有效期都是 2026-08-04 至 2099-12-31，来源状态均启用。用户本轮明确指定将来源公开显示主体“吴同”绑定项目已核定的稳定用户一。通过只读查询确认该用户启用、未删除且是超级管理员成员，仅绑定该用户，不向该角色的其他成员授权；远端用户二不作为本地用户编号。

## 页面与交互

规则列表支持名称、分类、状态查询，编号和创建时间排序、选择、刷新、列配置及分页。新增默认禁用，920px 弹窗复用分类页的多区间掩码字段组件；修改时分类只读。数据资产和数据查询场景可选，数据服务、底层脱敏和自定义映射沿来源禁用。启用记录不可删除，批量删除先显示可删和不可删数量，只提交禁用记录的原子集合。

规则详情是独立页面，包含信息摘要、“敏感清单”和“详细信息”页签。敏感清单通过资产提供方正式 API 查询明确规则关联，保留资产维护范围和原敏感清单详情、删除权限，不借治理查询权限越过资产对象授权。来源非空行具有详情弹窗及删除动作；本地删除仍携带修订并应用已有禁用约束。

白名单列表同样支持查询、排序、分页、选择、启停和禁用项删除。新增与修改为 800px 弹窗，详情为 800px 只读弹窗。名称最多 50，允许中英文、数字和下划线；描述最多 256。分类修改时只读，新增排除已存在白名单的分类，目录不可选。只有用户主体可选，角色和部门沿来源禁用。

选择用户弹窗宽 1000px，支持登录账号、手机号查询及多选、分页和已选回填。来源账号对用户列表接口得到 403，只能观察到空态及交付代码；本地使用 system-api 的必要字段分页契约和真实权限，不复制来源权限失败，也不拿昵称冒充登录账号。长编号保持字符串或无损 Long，表格单行省略并可查看完整值。

## 权限、授权与执行边界

规则及白名单定义属于平台共享治理策略，沿现有查询、新增、修改、删除权限。规则工作台复用 SafetyRuleService、不可变发布版本、JSONB 摘要、SafetyMaskEngine 和分类锁，不把普通算法接口改成仅支持展示掩码。保存和启停校验规则版本及不透明修订令牌；白名单更新、启停和删除使用行修订及事务，数据库触发器覆盖旧入口的版本递增，避免新旧编辑入口互相覆盖。

新工作台的直接策略授权使用独立 `AUTHORIZED` 状态，并同时要求 `USER_CONFIRMED_IMPORT` 或 `LOCAL_POLICY_AUTHORIZATION` 依据和真实本地授权事件。0235 的 `IMPORT_AUTHORIZATION` 只记录本轮用户确认迁入，不伪造来源审批人、审批结果或历史。旧的 DRAFT→PENDING→APPROVED 审批入口保留，但不能把直接授权策略降为旧状态。旧版只读取 APPROVED，因此不会在部署窗口把新增三条分类策略当作全局豁免。

三条策略仅为本地用户一、各自 CATEGORY 和 QUERY 读取契约，截止日完整包含当天；不扩成角色全体、GLOBAL、ALL、数据服务或导出授权。原全局豁免协议只有真实 GLOBAL 可以跳过整次脱敏，无对象上下文时 CATEGORY 不会变为全局。

SQL 查询从资产正式 API 获取精确数据库、schema、表和当前字段的分类事实，并将绑定修订、分类、规则及白名单决策纳入策略指纹；没有物理绑定的来源目录不能伪装成物理数据库。既有 DENY 不被白名单覆盖。资产迁入快照预览在已有对象范围校验后，从服务端清单构造字段分类并调用治理的认证掩码接口，非敏感字段及精确十进制字符串不变。缺失身份、策略通道不可用或事实变化不会放行原始敏感结果。规则应用场景区分资产展示与数据查询；规则缺失、停用或不可核验时使用本地保护性掩码，不声称已经观察到来源执行器采用同一算法。

技术复用检索覆盖 rpc、安全、MyBatis 和治理规则现有组件。证书识别复用 `VerifiedServicePeerResolver`，客户端复用 `MutualTlsFeignClients`；业务侧只保留治理服务允许列表、领域 DTO 和配置组装，没有复制 TLS 或数据库执行机制。资产事实接口只向认证治理服务开放，网关不向浏览器开放 RPC。

新增资产事实通道需要治理客户端配置 `yudao.asset.sensitive-policy.client.ssl-bundle`，资产提供方配置 `yudao.asset.sensitive-policy.rpc.peers` 中的治理服务证书指纹。快照掩码沿既有 `yudao.governance.standard-term.client.ssl-bundle` 和治理对资产服务的认证通道。缺少证书配置时拒绝调用，不为演示降级为未认证 RPC。此记录不保存真实证书、密钥、账号或连接凭据。

用户选择独立使用 `AdminUserOptionApi` 的窄接口及服务身份门禁，不向原通用用户 API 增加未认证入口。治理客户端需要 `yudao.system.user-option.client.ssl-bundle`，system 提供方需要 `yudao.system.user-option.rpc.peers` 的治理服务证书指纹；同时保留业务查询权限和系统用户部门数据范围。

### 本机规则明细与白名单联调

在 `yudao-cloud` 根目录使用现有证书工具分别准备两条回环通道。已生成的证书会复用，私钥保存在当前用户的本地配置目录。

```sh
python3 deploy/prepare_local_rpc_tls.py \
  --directory "$HOME/.local/share/datahub/sensitive-policy-tls" \
  --client governance-sensitive-policy --server asset-sensitive-policy --port 55414 \
  --context assetSensitivePolicyApi --bundle-property yudao.asset.sensitive-policy.client.ssl-bundle \
  --peer-property yudao.asset.sensitive-policy.rpc.peers.governance

python3 deploy/prepare_local_rpc_tls.py \
  --directory "$HOME/.local/share/datahub/user-option-tls" \
  --client governance-user-option --server system-user-option --port 55481 \
  --context adminUserOptionApi --bundle-property yudao.system.user-option.client.ssl-bundle \
  --peer-property yudao.system.user-option.rpc.peers.governance
```

使用普通 Asset、System、Governance 的 `local` 配置启动。若 Governance 的运行参数中仍有指向旧版 `runtime/sync-tls/governance-client-tls.yaml` 的 `spring.config.additional-location`，迁至上述通道时移除这一项，避免旧配置将请求转向 55403。Asset 和 System 启动后可分别在规则详情查看敏感资产清单，在白名单编辑页按账号查询用户。

## SQL 执行顺序

已有库先具备当前单租户结构，以及 `sql/postgresql/migrations/0227_asset_sensitive-list.sql`、`sql/postgresql/migrations/0234_governance_qdata-classification-rules.sql`，再执行 `sql/postgresql/migrations/0235_governance_qdata-whitelist-policies.sql`。其他环境执行前必须确认稳定用户一确为部署目标已授权身份；不能按同名、同号或角色全部成员猜测。

0235 已纳入版本历史，当前 SHA-256 为 `6fb85ef8caea4648516225a5266c3d77525af6a11ea10861f62477197114c269`，不可原地修改。新库使用 `sql/postgresql/datahub-center.sql`，唯一基线标记为 0235，迁移块仅包含一次；已有库不能以全量基线升级。

本轮执行前复核发现开发库已经具备完整迁入状态，故未重复运行 SQL。随后只读确认三条 AUTHORIZED 策略、三个本地授权事件、25 条精确规则关联及技术修订均符合预期；52 条规则及版本、分类和目录、敏感清单其余业务与来源审计、申请、工单、授权、交付、菜单和角色菜单摘要与此前只读快照一致。已有写入会话的执行者及当时所用文件摘要没有独立证据，不将其归于本轮核验助手。

## 验证

真实 PostgreSQL 18.4 已验证迁移首跑、重放、编辑与墓碑后重放、全新基线、用户停用及角色撤销失败回滚、同分类冲突失败回滚、十个数据库约束、直接授权事件、通用与 CAS 更新版本只推进一次，以及旧版只接受 APPROVED 时看不到新增策略。故意更改本地规则编号后仍按来源身份正确解析关联，说明未把远端编号当作本地主键。

前端边界与变更文件只读 Oxlint、ESLint、Stylelint 通过，完整 Vue/TypeScript 通过，364 个测试文件的 3,199 项测试通过，生产构建 11/11 成功。本轮定向回归 49 项，其中 31 项新增、18 项为原分类及类目页面回归。13 个真实组件受控视觉场景覆盖两列表、规则分类选择、规则新增和多区间修改、规则两个详情页签、非空敏感列表及详情、白名单新增、账号选择、修改和详情；无浏览器异常、坏图、字体加载失败或页面溢出。临时入口、fixture 和受控 TS 配置均已删除，最终 dist.zip 含 4,226 项，不含验收临时文件。

后端治理、系统和资产受影响模块及依赖编译通过，74 项不同测试通过，失败、错误及跳过均为零；其中 32 项使用真实 PostgreSQL（治理 11、资产敏感清单 12、资产迁入快照 9）。其余覆盖 HTTP 权限与契约、读取策略、分类脱敏、用户候选投影和认证 RPC 等风险边界，属于本次变更的定向验证，不代表全仓 Java 测试。最终 `python tools/quality/run_all.py` 通过，覆盖 103 个 SQL、1,094 个错误码、182 个 POM 和 6,004 个 Java 文件，DB Switch 边界无违规；前后端 `git diff --check` 通过。

受控视觉验收独立于真实登录端到端测试，不将测试样本、临时认证或验收入口作为产品数据交付。实际开发服务尚未由本轮重启，新增认证 RPC 的部署配置及完整微服务登录端到端验证仍需区分于编译、数据库和受控组件检查。
