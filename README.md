# Loop-- · iOS

<img src="Documentation/AppIcon.png" alt="Loop 应用图标" width="96">

Loop-- 基于 [LoopKit/Loop](https://github.com/LoopKit/Loop)，支持 iPhone 和 Apple Watch。本仓库为 MiniMed 保留本机蓝牙直连，并增加通过 Loop Server 和独立手表客户端访问 RileyLink 或 OrangeLink 的实验功能。

> [!WARNING]
> 本项目未经治疗用途批准。远程连接能触发真实设备通信，仅限模拟设备或与人体断开的独立台架。构建通过不能证明输注安全。

<img src="Documentation/Screenshots/Phone%20Home.png" alt="Loop 状态首页" width="170"> <img src="Documentation/Screenshots/Phone%20Presets.png" alt="临时预设" width="170"> <img src="Documentation/Screenshots/Phone%20Statistics.png" alt="统计页" width="170">

## 选择连接方式

| 方式 | 通信路径 | 适用场景 |
| --- | --- | --- |
| 本机直连 | iPhone → 蓝牙桥接器 | 桥接器在手机附近 |
| 远程连接 | iPhone → Loop Server → OPPO Watch → 蓝牙桥接器 | 桥接器在手表附近，两端均可联网 |

两种方式互斥。远程断线后不会自动切到本机蓝牙。独立的 [Loop Watch](https://github.com/Enigma-Soul/Loop--/tree/loop-watch) 客户端运行在 OPPO Watch 上，与 iOS 包附带的 Apple Watch 应用分开维护。

## 远程台架配对

1. 按 [Loop Server 部署说明](https://github.com/Enigma-Soul/Loop--/tree/loop-server#readme) 配置 HTTPS 和 WebSocket，再按 [手表安装说明](https://github.com/Enigma-Soul/Loop--/tree/loop-watch#readme) 安装客户端。
2. 在手表的 **设置 → 蓝牙设备** 连接桥接器。等固件读取完成，打开 **设置 → 手机配对**。
3. 在 iPhone 的 MiniMed 初始设置或泵设置中，打开 **设备 → 使用 Loop Server 远程连接**。扫描手表二维码，或导入配对链接。单独粘贴 HTTPS 服务链接时还需填写手表令牌。
4. 首次配对时核对两端校验码，完全一致后分别确认。配对码和链接可能包含令牌，请勿分享。

### 排查连接

| 现象 | 检查方法 |
| --- | --- |
| 已连接服务器，等待手表 | 查看手表的蓝牙状态和当前任务。服务器在线只说明网络可达。 |
| 上次通信未确认 | 保持暂停，先独立核对泵记录，切勿重复发送。确认结果后在手表的 **设置 → 核对通信** 处理。 |
| 桥接在线，泵数据过期 | 在泵设置查看上次同步时间。超过 12 分钟或没有有效记录时会提示过期。可在台架上使用 **刷新泵数据**。 |
| 通信慢 | 在远程连接详情对比最近三次完整会话的排队、往返和手表处理耗时。 |

在 iOS 系统设置中为 Loop 开启 **后台 App 刷新**。系统决定实际唤醒时间，应用挂起时连接仍可能中断。恢复后会重新验证会话，过期请求不会重发。

## 下载 iOS 构建

在 [iOS IPA 工作流](https://github.com/Enigma-Soul/Loop--/actions/workflows/ios-ci.yml) 中选择对应分支和提交，打开成功的运行记录，从 **Artifacts** 下载。

| 最低系统版本 | 未签名 IPA | TrollStore IPA |
| --- | --- | --- |
| iOS 16.3 | `Loop-iOS-16.3-unsigned.ipa` | `Loop-iOS-16.3-TrollStore.ipa` |
| iOS 17.6 | `Loop-iOS-17.6-unsigned.ipa` | — |

未签名包需要自行签名。16.3 的 TrollStore 包使用固定的 ad hoc 标识 `ENIGMASOUL`，从旧标识 `LOOPTEST16` 覆盖安装后的钥匙串访问尚未验证。

## 开发与验证

日常开发使用 `develop`。本仓库只接受从 `develop` 到 `main` 的稳定版 PR。提交 PR 后，[工作流](.github/workflows/ios-ci.yml) 会检查来源，并对同一份 iOS 源码及固定的 LoopWorkspace 版本分别构建 16.3 和 17.6。依赖兼容改动位于 [Scripts/Patches](Scripts/Patches)，模拟通信测试位于 [Scripts/Tests/LoopLink](Scripts/Tests/LoopLink)。

手表和服务器分别维护在 `loop-watch` 和 `loop-server` 分支。通用设备兼容性和 Loop 原理请查阅 [Loop Docs](https://loopkit.github.io/loopdocs/)。本项目沿用 [LoopKit](https://github.com/LoopKit/LoopKit)、[LoopAlgorithm](https://github.com/LoopKit/LoopAlgorithm) 和 [LoopWorkspace](https://github.com/LoopKit/LoopWorkspace)。
