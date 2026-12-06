# 原签名与云端交付准备（2026-10-22）

## 2026-10-24 新版发行授权

用户本轮明确要求“改进我们的足迹涂色，发布新版，我要用”，覆盖下文仅准备时“不合并、不发布”的阶段性限制。本轮将 PR124 中经审阅的签名隔离代码纳入 v0.69 任务分支；不改变受保护环境的分支访问规则，不提取私钥。正式版本只从通过检查的 main 提交运行原签名作业，并由现有发布工具核对后发行。下文记录保留其原日期和验收边界。

本次用户明确授权迁移原签名，覆盖历史“私钥只留本机”的限制；禁止换证书、合并、正式发布或改变公开下载入口。现有业务 PR 不被本准备分支替代。

包名 `cn.walkpaint`；原证书 SHA256 `21b74e3e2a10e12da8284d4e6bd7d99e55b00a385215902e94d7896f7a46c967`。
已实际下载 `v0.68` 的 APK，核对大小、SHA256、包名与证书；本机原私钥完成随机挑战签名并验证。

## 凭据隔离

原材料只写入 GitHub Environment `android-signing`：`WALKPAINT_KEYSTORE_BASE64`、`WALKPAINT_STORE_PASSWORD`、`WALKPAINT_KEY_PASSWORD`。Base64 仍是私钥。环境只允许 main 和本准备分支，不允许 PR 合并 ref 或任意功能分支；普通 PR 工作流无环境、无正式 Secrets 引用。

`Original signing readiness` 仅手动运行或由本受限准备分支推送触发。无正式凭据的 product 作业编译当前源码的 debug 和 unsigned release；单独受保护的 signing 作业核对同次运行、同提交的候选，再用原证书签署真实产品 APK。验收 APK 与公开哈希回执只保存 3 天，不创建 Release 或更新下载通道，密钥不进缓存或附件。另用合成 APK 验证缺项、错误密码和错误证书拒绝；该探针不能替代真实产品构建和数据验收。运行结果以对应提交 Actions 为准。

开发包使用独立应用 ID，正式包仍保留原包名。正式 release 构建不读取本机 debug.keystore 或仓库 keystore.properties；普通 debug 仍使用 Android 开发签名，不能冒充正式升级包。正式构建未显式传 `-PunsignedRelease=true` 就拒绝；该参数只生成 unsigned 候选。最终签名通过 `cloud/sign_apk.py --input <unsigned.apk> --output <new.apk>`，只从 SIGNING_KEYSTORE_BASE64 / SIGNING_STORE_PASSWORD / SIGNING_KEY_PASSWORD 环境变量读取原身份，先验证证书、私钥、包名及非调试标记。缺项或错误时不交付 APK。

## 备份与恢复边界

GitHub Secrets 不可导出，不能是唯一副本。仓库外独立 DPAPI 加密备份已完成恢复到临时目录、逐字节比对、证书及私钥挑战验证。该副本依赖原 Windows 用户 DPAPI 配置；跨机器、Windows 账户丢失后的长期灾难恢复尚未验证，不能据此删除原文件或原用户配置。具体本地路径仅在本次本地交付报告中保留。

## 未验收

本次没有安装/卸载 App、合并或发布。数据库/JSON 版本迁移、旧备份到新版本恢复、图片视频导入失败、空间不足、进程中断及恢复、系统覆盖安装和真机数据保留均需分别验证，原证书一致不代表这些场景通过。测试只用合成资料。

## 2026-10-23 接续与可移植恢复

真实产品构建单独使用受分支限制的 `android-build` Environment，只有复用原配置的 `WALKPAINT_AMAP_APPLICATION_KEY`，没有原签名私钥。地图配置通过 `ORG_GRADLE_PROJECT_walkpaintAmapKey` 环境注入，正式候选保留 ARM64 和地图 Key 必需检查；普通开发包继续无生产配置构建。APK 编译或签名成功不代表地图加载、GPS 或高德后台授权已经验收。

新增 AES-256-GCM 恢复格式 `H516AR01`，包含原 keystore 的完整字节、原密码与身份声明；解密及验证仅需 JDK 21，不依赖 Windows 用户、DPAPI 或原电脑。加密包保存在仓库之外的私人备份存储，原材料和旧 DPAPI 副本均保留。解密凭据单独保存于 `android-signing` Environment 的 `WALKPAINT_RECOVERY_KEY_BASE64`，不与加密包同存；本机另有受保护的凭据回退副本，不能把该回退副本当作独立跨机器保障。

恢复路径：有权限的代理从私人备份存储取回加密文件、核对加密文件 SHA256，以安全 API 将**加密文件**送入本仓库可信准备分支的 `Original signing readiness` 手动工作流的 `archive_base64` 输入。工作流从受保护环境注入解密凭据，在一次性 Linux 机器内存中解密，比较完整 keystore 摘要、固定证书和包名，并使用恢复的原私钥完成随机挑战。只记录公开摘要和结果，不输出原材料，不上传恢复后的密钥。`cloud/RecoveryVerify.java` 也可由隔离 JDK 环境调用；解密凭据只能经环境安全注入。输入损坏或错误凭据时拒绝恢复。

加密格式可移植、本机恢复成功、云端副本读回成功、独立云机器实际恢复是四项不同证据；本机检查不能代替跨机器恢复。私有 Actions 若被付款／支出限制拦截，记为未运行，不能据此删除原材料。GitHub 环境访问和私人备份存储访问均须可恢复；两项云账号访问丢失的灾难场景尚未验收。实际结果和运行链接见本 PR 的交接。

## 2026-12-06 指纹锚点（只读校验，不碰密钥）

**问题**：`release/signing-identity.json` 与被信任它的代码在同一分支。`sign_apk.py` 的证书比对、发布作业的回执比对、`RecoveryVerify.java` 的三方比对，期望值全部取自这个文件。于是「改掉 `certificateSha256` + 换一份新 keystore」能让全部断言继续保持绿色，而已经装机的手机从此收不到覆盖升级——这正是 issue #24 描述的形状。自洽不等于一致：检查证明的是「内部没矛盾」，不是「和过去是同一把钥匙」。

**做法**：新增 `cloud/signing_anchor.py`（策略与解析，纯函数）与 `cloud/verify_signing_anchor.py`（CI 入口）。把期望指纹钉到**已经公开发布的 APK** 上——下载 latest 正式版的 ARM64 包，用 `apksigner verify --print-certs` 读它实际携带的证书 SHA-256，与 identity 比对。换钥匙于是必须先覆盖一个公开 Release 附件（会留痕），而不是安静地编辑一个 JSON。

同一校验把 `publishedTag` 与 `publishedApkSha256` 也读起来了。这两个字段此前没有任何脚本引用，且长期停在 `v0.68`（实际已发到 `v0.70`）；现在它们与 latest Release 的 tag 和附件摘要逐一比对，过期即失败。两个没人读的历史字段比没有历史更危险，因为它看起来像记录。

**落点**：`.github/workflows/signing-anchor.yml`（`pull_request` / `main` push / `workflow_dispatch`，无 Environment、无 Secrets、仅 `contents: read`，可在任意 PR 上跑），以及 `publish-signed-release.yml` 中发布前的同名校验步骤。发布作业本身不新增权限。

**失败码**（都只输出代码，不回显证书材料或工具输出）：

| 代码 | 含义 |
| --- | --- |
| `SIGNING_IDENTITY_*` | identity 结构非法：字段缺失、摘要非 64 位小写十六进制、schema 非 1、包名/仓库/标签格式错误 |
| `SIGNING_ANCHOR_MISMATCH` | 已发布 APK 的证书不是本分支声称的那一把（或存在额外签名者） |
| `SIGNING_RECORD_TAG_DRIFT` / `SIGNING_RECORD_APK_DRIFT` | identity 记录的版本或摘要已落后于 latest Release |
| `PUBLISHED_RELEASE_HAS_NO_APK` / `PUBLISHED_RELEASE_AMBIGUOUS_APK` | Release 无 APK，或无法唯一确定手机包 |
| `PUBLISHED_RELEASE_UNREADABLE_RATE_LIMIT_SET_GITHUB_TOKEN` | 匿名 API 共享出口被限流（见 issue #85）；应带 token 重跑，不能据此判断钥匙 |

**发版收尾新增一步**：发布新版本后，把 `publishedTag` 与 `publishedApkSha256` 更新为新版本及其 APK 摘要，否则锚点作业会红。这个强制是有意的——记录漂移应当在发布当天被看见，而不是等到需要恢复的那天。校验不读取 keystore、密码或私钥，也不改变恢复路径；原 AES-256-GCM 归档与 `RecoveryVerify.java` 的挑战流程保持不变。

**边界**：本校验只证明「本分支的期望身份与上次公开发布一致」，不能证明私钥仍可用（那是签名作业和恢复作业的证据），也不能证明备份存在（那是本文件上一节的恢复演练）。三项证据互不替代。
