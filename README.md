# Loop Watch

国行 OPPO ColorOS Watch 的台架联调客户端。手表通过蓝牙连接 RileyLink 或 OrangeLink，经 Loop Server 与 iPhone 交换加密的设备指令、响应和通知。原有模拟探针和蓝牙状态上报独立运行。选择「设置 → 停止后台」可关闭服务并退出，重新打开应用会恢复服务。系统省电策略仍可能限制后台运行。

> [!WARNING]
> 新版可以触发真实的无线通信。仅用于与人体断开的独立台架或模拟设备。请勿分享配对码或含令牌的链接。

## 下载与安装

打开 [OPPO Watch CI](https://github.com/Enigma-Soul/Loop--/actions/workflows/watch-ci.yml?query=branch%3Aloop-watch) 最近一次成功运行。在 Artifacts 中下载 `loop-watch-debug`，解压后在产物根目录打开 PowerShell 7。手表开启调试并连接 ADB 后运行下面的脚本。

```powershell
$env:LOOP_WATCH_ENDPOINT = 'https://watch.example.com'
./Install-Watch.ps1
```

令牌优先使用显式指定的 `-Credentials` 文件，其次读取当前进程、当前用户的 `LOOP_WATCH_TOKEN`，均未设置时提示输入。若希望以后免输入，可在可信的 Windows 电脑上执行一次以下命令。用户环境变量以明文保存，同一用户的其他程序也能读取。

```powershell
[Environment]::SetEnvironmentVariable('LOOP_WATCH_TOKEN', (Read-Host 'Watch token' -MaskInput), 'User')
```

脚本从环境变量 `LOOP_WATCH_ENDPOINT` 读取可信 HTTPS 地址，未配置时停止安装。示例为 `https://watch.example.com`。可用 `-Adb` 指定 adb.exe 路径，`-Serial` 选择设备，`-Credentials` 指定包含 `watch.token` 的本地 JSON 文件。脚本使用 `adb install -r` 安装调试 APK，通过 `run-as` 将配置送入应用私有目录。应用启动后加密保存并删除临时配置。仅在可信电脑上使用，勿将凭证文件提交到仓库。

从 5edad795 起，分支推送构建使用固定调试证书。旧版临时证书不同会导致覆盖安装失败，脚本不会自行卸载。安装能力和独立网络受手表型号、固件及运营商配置影响，需要在目标设备上验证。

## 连接服务器

首页显示服务器和蓝牙状态、当前任务及最近一次握手耗时。探针确认后显示从手表发送回执到收到确认的往返耗时。进入「设置 → 服务设置」，填写可从手表访问的 HTTPS 基址（应用自动转换为 WSS）和具有 `sim-watch` 权限的台架令牌。调试构建允许使用已安装到手表的测试 CA。服务端的设置说明在 [loop-server 分支](https://github.com/Enigma-Soul/Loop--/tree/loop-server)。

## 蓝牙设备与手机配对

进入「设置 → 蓝牙设备」并授权。手表扫描 12 秒，按蓝牙地址区分同名设备。核对设备名称和地址，点选要连接的设备。信号强度（dBm）仅供参考。手表会核对 RileyLink 主服务、数据和响应计数特征。切换设备时，先点「断开连接」，再点「重新扫描」。手表只记住最后一台通过校验的设备。掉线后由系统等待该地址重新出现。手动断开会删除记录，直到再次点选设备。

1. 等待手表读取蓝牙和无线固件版本。若扫描超时，请确认设备没有被其他客户端占用。
2. 在手表打开「设置 → 手机配对」。二维码包含服务链接和同一个手表令牌。
3. 在 iPhone 的 MiniMed 设置向导中，点「设备」下的「使用 Loop Server 远程连接」，扫码或导入链接。确认两端校验码一致后，分别在手机和手表上确认。
4. 如要改绑，在手表选择「解除配对」，在手机选择「退出远程连接」。更换手表连接的蓝牙设备或服务凭据后需重新核对身份。

配对校验只在首次绑定时出现。已授权会话沿用 iPhone 原有的操作确认，手表不再逐条弹窗。请求从手机生成起满 2 秒即失效，手表在进入蓝牙队列前和写入前检查时效。过期请求会被丢弃并返回未执行，过期回执不能解除未确认状态。

网络断开时不会重发设备指令。若发送结果未知，手表会暂停远程连接。请先独立核对设备记录，再打开「设置 → 核对通信」。探针回执仅用于验证网络。

## 本地构建

使用 JDK 17、Android SDK Platform 35、Build Tools 34.0.0 及 Gradle 8.14.2。

```powershell
cd Loop-Watch
gradle --no-daemon :app:assembleDebug
```

输出位于 `Loop-Watch/app/build/outputs/apk/debug/app-debug.apk`。CI 在手表代码或构建流程变更时自动构建并上传调试 APK。
