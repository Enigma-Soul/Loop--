# Loop for iOS

<img src="/Documentation/AppIcon.png?raw=true" alt="Loop app icon" width="128">

## 开发与发布

本仓库基于 [LoopKit/Loop](https://github.com/LoopKit/Loop)。MiniMed 支持本机蓝牙直连，也可以通过 Loop Server 使用手表连接的 RileyLink 或 OrangeLink。两种连接互斥。

| 分支 | 用途 |
| --- | --- |
| `main` | GitHub 默认分支和稳定版。仅接收本仓库 `develop` 通过 CI 的 PR |
| `develop` | 日常开发和测试。临时分支使用 `feat/*`、`fix/*`、`test/*` |
| [loop-watch](https://github.com/Enigma-Soul/Loop--/tree/loop-watch) | 独立的 OPPO Watch 客户端 |
| [loop-server](https://github.com/Enigma-Soul/Loop--/tree/loop-server) | 独立的服务器 |

### 台架配对

> [!WARNING]
> 远程链路可以触发真实设备通信，仅供与人体断开的独立台架测试。系统挂起应用或网络中断都可能使会话失效。请勿用于连接人体的设备。

1. 使用支持远程会话的服务器和手表版本。在手表连接蓝牙设备，等待固件读取完成，再打开「设置 → 手机配对」。
2. 在 iPhone 添加 MiniMed 泵的 RileyLink 设置页，点击「设备」下的「使用 Loop Server 远程连接」。已有本机直连时，先断开直连。
3. 扫描手表二维码，或导入配对链接。使用纯 HTTPS 服务链接时需单独填写手表令牌。手机不显示已保存的地址和令牌。
4. 首次配对时核对两端校验码并分别确认。看到固件信息后，返回设备列表继续设置。后续通过已保存的身份重新连接。

连接中断后不会将旧指令转交给新会话，也不会自动切到本地蓝牙。若提示结果未知，请勿重复发送，独立核对记录后再在手表上选择「核对通信」。要恢复本机直连，请在手机上选择「退出远程连接」。重新配对前还需在手表上选择「解除配对」。

### iOS 构建

在 [Actions](https://github.com/Enigma-Soul/Loop--/actions) 查看开发构建。同分支新提交会取消过期构建。工作流合入默认分支后，可通过 `gh workflow run ios-ci.yml --ref develop` 手动构建。

两档最低系统版本共用当前提交、LoopWorkspace 依赖和 Release 配置。依赖兼容补丁位于 [Scripts/Patches](Scripts/Patches)，构建步骤见 [ios-ci.yml](.github/workflows/ios-ci.yml)。两档均生成 unsigned IPA，仅 16.3 生成 TrollStore IPA。TrollStore 包使用固定的 ad hoc 标识 ENIGMASOUL，旧版 LOOPTEST16 的覆盖安装与钥匙串访问尚未验证。

- `Loop-iOS-16.3-{unsigned,TrollStore}.ipa`
- `Loop-iOS-17.6-unsigned.ipa`

从已验证的稳定提交推送 `v*` 标签后，CI 会在三个产物全部通过检查时创建 GitHub Release。迁移前的 iOS 提交保存在 `archive/pre-unify/*` 标签下。

> [!WARNING]
> 统一版仍在验证中。打包成功不能证明设备兼容性或输注安全性。请使用模拟设备测试。

## Upstream overview

[![Join the chat at https://loop.zulipchat.com](https://img.shields.io/badge/zulip-join_chat-brightgreen.svg)](https://loop.zulipchat.com)

Loop is an open-source automated insulin delivery app for iPhone and Apple Watch. It reads glucose from a continuous glucose monitor (CGM), forecasts glucose from insulin, carbs and recent trends, and adjusts delivery on a compatible insulin pump. It is a stone resting on the boulders of work done by many others.

Loop is built on [LoopKit](https://github.com/LoopKit/LoopKit), a set of frameworks for data storage, retrieval and calculation, and on [LoopAlgorithm](https://github.com/LoopKit/LoopAlgorithm). Pump and CGM support comes from separate plugins, and the app is built from [LoopWorkspace](https://github.com/LoopKit/LoopWorkspace).

Please understand that this project:
- Is highly experimental
- Is not approved for therapy

<a href="/Documentation/Screenshots/Phone%20Home.png"><img src="/Documentation/Screenshots/Phone%20Home.png?raw=true" alt="Status screen with glucose, active insulin and active carbs charts" width="170"></a>
<a href="/Documentation/Screenshots/Phone%20Bolus.png"><img src="/Documentation/Screenshots/Phone%20Bolus.png?raw=true" alt="Meal bolus screen with a recommended bolus" width="170"></a>
<a href="/Documentation/Screenshots/Phone%20Presets.png"><img src="/Documentation/Screenshots/Phone%20Presets.png?raw=true" alt="Presets screen" width="170"></a>
<a href="/Documentation/Screenshots/Phone%20Live%20Activity.jpg"><img src="/Documentation/Screenshots/Phone%20Live%20Activity.jpg?raw=true" alt="Live Activity on the Lock Screen" width="170"></a>

<a href="/Documentation/Screenshots/Phone%20Statistics.png"><img src="/Documentation/Screenshots/Phone%20Statistics.png?raw=true" alt="Statistics with glucose metrics and time in range" width="170"></a>
<a href="/Documentation/Screenshots/Phone%20Daily%20Insulin.png"><img src="/Documentation/Screenshots/Phone%20Daily%20Insulin.png?raw=true" alt="Daily insulin totals on the Statistics screen" width="170"></a>
<a href="/Documentation/Screenshots/Phone%20Add%20CGM.png"><img src="/Documentation/Screenshots/Phone%20Add%20CGM.png?raw=true" alt="Choosing a CGM" width="170"></a>

<a href="/Documentation/Screenshots/Watch%20Home.png"><img src="/Documentation/Screenshots/Watch%20Home.png?raw=true" alt="Apple Watch app" width="141"></a>
<a href="/Documentation/Screenshots/Watch%20Chart.png"><img src="/Documentation/Screenshots/Watch%20Chart.png?raw=true" alt="Glucose chart and forecast on Apple Watch" width="141"></a>
<a href="/Documentation/Screenshots/Watch%20Carb%20Entry.png"><img src="/Documentation/Screenshots/Watch%20Carb%20Entry.png?raw=true" alt="Carb entry on Apple Watch" width="141"></a>
<a href="/Documentation/Screenshots/Watch%20Bolus.png"><img src="/Documentation/Screenshots/Watch%20Bolus.png?raw=true" alt="Bolus on Apple Watch" width="141"></a>
<a href="/Documentation/Screenshots/Watch%20Presets.png"><img src="/Documentation/Screenshots/Watch%20Presets.png?raw=true" alt="Presets on Apple Watch" width="141"></a>

<sub>Screenshots are from the iOS Simulator with simulated CGM and pump data.</sub>

# Features

- **Automated insulin delivery.** Loop forecasts glucose several hours ahead and adjusts delivery with each new glucose reading, using either temporary basal rates or automatic boluses.
- **Meal and correction boluses** with a recommended amount and a forecast of where glucose is heading. Carb entries can include food type, absorption time and saved favorite foods.
- **Presets** that temporarily adjust insulin needs and correction range: pre-meal, your own custom presets, and built-in activity presets for walking, jogging, biking and strength training (which can be hidden). Presets can be scheduled, and in-app training explains how to use them.
- **Statistics**: GMI, average glucose, variability and time in range, an ambulatory glucose profile, and daily insulin totals split into basal, automatic bolus and manual bolus.
- **Live Activity** on the Lock Screen, in the Dynamic Island and on CarPlay.
- **Apple Watch app** with glucose and forecast, carb entry, bolus and presets.
- **Alerts** for glucose and device conditions, with urgent alerts that sound even when the phone is silenced or in a Focus.
- **Data sharing** with Apple Health, and upload to Nightscout and Tidepool through optional services.

# Supported devices

- **Pumps:** Omnipod 5, Omnipod DASH and Omnipod Classic (Eros, with RileyLink); older Medtronic pumps (with RileyLink); Medtrum Nano (200U and 300U).
- **CGMs:** Dexcom G5, G6, ONE, G7 and ONE+; FreeStyle Libre 1, 2 and 2+ (through MiaoMiao or Bubble transmitters, or EU Libre 2 directly); FreeStyle Libre 3 and 3+; Eversense E3 and 365; and readings from Dexcom Share or Nightscout.

See [Loop Docs](https://loopkit.github.io/loopdocs/) for the exact models and requirements.

# Documentation

Please visit the [Loop Docs](https://loopkit.github.io/loopdocs/) for installation, algorithm, and other details. Loop is built from [LoopWorkspace](https://github.com/LoopKit/LoopWorkspace), in a web browser with GitHub Actions or on a Mac with Xcode.

For FAQs, how to contribute to open source aspects of Loop and other tips, refer to the [Wiki](https://github.com/LoopKit/Loop/wiki).

Questions and discussion are welcome on [Loop Zulip](https://loop.zulipchat.com).

# License and Code of Conduct

Please read the [LICENSE](/LICENSE.md) and [CODE_OF_CONDUCT](/CODE_OF_CONDUCT.md)
