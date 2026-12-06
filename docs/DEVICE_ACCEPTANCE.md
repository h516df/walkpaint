# 真机验收：从一句话变成一道门

## 为什么要有这份文档

这个 App 的核心不是「代码跑通」，而是**在户外的真实世界里跑通**：冷启动能不能拿到定位、揭开的迷雾与实际走过的路是否一致、锁屏之后记录会不会断、连续两小时会不会把电吃光。

这些东西**CI 造不出来**。合成夹具、模拟器、Linux runner 都只能证明代码不自相矛盾，不能证明一台真手机在太阳下、在口袋里、在信号差的路口仍然是对的。

在 v0.69 和 v0.70 的验收记录里，这一项一直写着 `"device_acceptance": "not run"`。问题不在这个值，而在于**没有任何东西读它**：每一版都可以安静地跳过，而记录看起来像是「已经登记过了」。

## 记录在哪

```
docs/acceptance/v<版本号>/checks.json    # 例如 docs/acceptance/v0.70/checks.json
```

`device_acceptance` 字段只有三种合法取值：

| 取值 | 含义 | 能否发版 |
| --- | --- | --- |
| `passed` | 真机上按下面清单全过，且带证据 | 直接放行 |
| `not run` | 还没跑 | 需显式承认（见下） |
| `blocked` | 想跑但跑不成（无设备、出门条件不具备） | 需显式承认 |

任何其它取值（包括空、拼错、自己发明的新状态）一律**失败**。门禁不认识的东西不会通过。

## 七项清单

写 `passed` 时，这七项缺一不可，每项都要有 `evidence`（写清楚机型、地点、时间、实测数字）：

| key | 通过标准 |
| --- | --- |
| `cold_start_fix` | 户外冷启动 60 秒内取得定位，落点在人所在位置 20 米内且不漂移 |
| `outdoor_record` | 户外实走/实骑一段，地图上的线与实际路径一致（不穿墙、不画直线抄近路） |
| `fog_matches_track` | 迷雾只沿真实走过的路径揭开，未走过的地方不揭开 |
| `screen_off_recording` | 锁屏 10 分钟以上持续记录，解锁后轨迹连续、无缺口、无重复点 |
| `battery_2h` | 连续记录 2 小时，耗电可接受，进程未被系统杀死；记录实际耗电百分比 |
| `resume_after_process_death` | 手动杀掉进程后重开，记录恢复，历史不丢、不重复 |
| `upgrade_in_place_preserves_history` | **覆盖安装**新版本后，历史足迹与涂色完整保留（项目红线，不可卸载清库） |

`upgrade_in_place_preserves_history` 是硬性项：这个项目所有其它取舍都建立在「覆盖安装、绝不卸载」之上，这一条不过，等于发布前提不成立。

## 怎么记录

```bash
# 1. 打印一份骨架，写到 docs/acceptance/v<版本>/checks.json
python cloud/check_device_acceptance.py --template

# 2. 按清单跑真机，把机型/Android 版本/实际安装的包摘要/时间/每项证据填进去
#    包摘要：sha256sum WalkPaint-v<版本>-arm64.apk

# 3. 本地先自检（与发布时同一条命令）
python cloud/check_device_acceptance.py --apk <APK路径> --source-commit <提交>
```

骨架里的 `device_acceptance` 故意写成 `unset`：没填完的骨架**永远过不了门**，不会因为「看起来像记录」而被当成记录。

## 发布时的门禁

`publish-signed-release.yml` 在签名校验之后、真正上传发布之前调用同一个脚本，并把回执作为构建产物保留：

- 记录里的 `apk_sha256` 必须等于**这次要发布的那份字节**；
- 记录里的 `source_commit` 必须等于**这次发布的那个提交**；
- `accepted_at` 必须带时区，且在 30 天以内（更早的验收对今天的包没有意义）；
- `counts.failures` / `counts.errors` 必须为 0。

所以「上次验过一个差不多的包」不算数。这是有意的：验收是关于某一份具体二进制的。

### 确实来不及验的时候

手动触发发布时把 `acknowledge_unverified_device` 打开：

```yaml
acknowledge_unverified_device: true
```

它会放行，但会做三件事：回执里记下 `status: acknowledged` 与记录里的原因、产物里保留这份回执、日志里留下这次是「明知未验而发」。**缺口从此是一个有名字的决定，而不是一个没人注意的省略。**

它**不会**放行这几件：测试失败、计数非零、记录缺失、记录格式不认识、以及清单里有任一项没通过。

## 现状

`v0.70` 的记录是 `not run`。也就是说，此刻按发布流程走会被这道门拦住——这正是它应该做的事情。填完上面七项并通过，把 `device_acceptance` 改成 `passed`，门就开了。

没有真机时的诚实做法是 `blocked` + 原因，而不是把 `not run` 悄悄改成 `passed`。
