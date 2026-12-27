# Loop Watch

国行 OPPO ColorOS Watch 的台架联调客户端。打开应用后，前台服务通过 WSS 接收模拟探针并回送编号。蓝牙状态变化时立即上报，每 15 秒发送心跳。断线后自动重连，退避上限为 30 秒。切换应用或熄屏时服务继续运行。选择「设置 → 停止后台」可关闭服务并退出，重新打开应用会恢复服务。系统省电策略仍可能限制后台运行。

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

## OrangeLink 蓝牙连通性

进入「设置 → 蓝牙设备」并授权。手表扫描 12 秒，按蓝牙地址区分同名设备。核对设备名称和地址，点选要连接的设备。信号强度（dBm）仅供参考。手表会核对 RileyLink 主服务、数据和响应计数特征。切换设备时，先点「断开连接」，再点「重新扫描」。手表只记住最后一台通过校验的设备。掉线后由系统等待该地址重新出现。手动断开会删除记录，直到再次点选设备。

若扫描超时，请确认测试设备没有被其他客户端占用。WSS 探针回执由模拟器生成，仅表示服务器通信正常。蓝牙连接不转发探针，也不会向泵写入指令。

## 本地构建

使用 JDK 17、Android SDK Platform 35、Build Tools 34.0.0 及 Gradle 8.14.2。

```powershell
cd Loop-Watch
gradle --no-daemon :app:assembleDebug
```

输出位于 `Loop-Watch/app/build/outputs/apk/debug/app-debug.apk`。CI 在手表代码或构建流程变更时自动构建并上传调试 APK。
