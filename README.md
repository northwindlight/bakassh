# bakaSSH

Android 上的 SSH 终端。终端仿真用 libvterm；日常显示使用字形位图、整行缓存与脏行追踪，
捏合缩放期间按每帧实际字号直接绘制文字并更新终端网格。

代码由 AI 编写。

## 为什么要有它

这个项目起于手机上滚动中文密集的 tmux / TUI：网格放大后，画面更新跟不上手势，
也容易遇到滚动区域、固定面板和本地选区之间的交互问题。

bakaSSH 保留 libvterm 的终端仿真和 JSch 的 SSH 传输，重点打磨 Android 上的终端显示与触摸交互。

## 当前亮点

- **面向中文密集的大网格 TUI。** 日常渲染复用字形与整行位图，追踪脏行；同为 154×134 网格时，
  2026-10-16 的 0.1.2 实测滚动平均 30.35 FPS，官方 Termux 0.118.3 为 17.11 FPS；当前版本尚未重测。
- **逐帧真实文字缩放。** 捏合期间按实际字号重新绘制文字、同步终端行列数；松手后恢复行缓存。
- **兼顾 TUI 与本地操作。** 处理滚动区域和固定面板的脏行更新；长按使用连续文本选区与浮动复制菜单，
  选择期间保留画面快照，减少与 tmux 鼠标模式的冲突。

## 真机滚动实测

2026-11-27，bakaSSH 0.4.8 与五款 Android 客户端在同一台 rpi5 上复测。209×193 下翻阅战国现场，bakaSSH 和 Termius 都能滚动远端正文；手指移动期间分别为 **64.06 和 85.08 FPS**。报告含固定中文负载、Claude / Codex 长会话、JuiceSSH 崩溃复测和可运行脚本。[六款客户端完整报告](benchmarks/android-scroll-20261127/README.md)

### 2026 年 10 月基线

2026-10-16，OPPO PLB110 / Android 16，真实 SSH + tmux TUI，关闭输入法。
以下三组均核对了实际终端 / PTY 为 **154 列 × 134 行**，使用相同的手机端往返滑动脚本与 Perfetto FrameTimeline 统计。

| 应用 | 整段平均 FPS | 手指移动期间 FPS |
|---|---:|---:|
| **bakaSSH 0.1.2** | **30.35** | **32.11** |
| 官方 Termux 0.118.3 | 17.11 | 17.50 |
| 本地改动版 Termux 0.118.0+tmuxfix3instr | 2.10 | 2.22 |

本次 bakaSSH 的整段平均帧率约为官方 Termux 的 **1.77 倍**。真实 TUI 内容随时间变化，
这组结果用于展示当时表现；它不是固定字节流、完全相同画面的渲染器微基准，也不能单独归因于某个补丁。

在更密的 **335×307** 网格下，bakaSSH 三轮平均 13.76 FPS；额外约 44 秒、18 次滑动未观察到 ANR 或终端退出。
JuiceSSH 3.2.2 在字号 2、209×193 网格的连续滚动中约 41 秒后发生输入超时 ANR，终端退回首页；
ConnectBot 1.11.0 因本次 tmux 场景无法正常滚动，未形成有效帧率结果。两者不列入上表的同网格比较。

**性能仍有提升空间：**bakaSSH 匹配网格的手势阶段仍有约 96.31% 的呈现帧被 FrameTimeline 标为 jank，
包含应用超时与 Buffer Stuffing，并未达到稳定 60 FPS。
逐轮结果、计数方法和限制见 [滚动性能实测](docs/滚动性能实测-20261016.md)。

## 接下来的方向

- **渲染性能：**已准备五种固定回放与软件 Canvas 分段基准；接下来采集真机基线，测量锁等待、栅格化与上传成本。改造顺序见 [渲染计划](plan.md)。
- **日常使用：**继续打磨界面、会话管理与后台稳定性，增加 SCP 文件传输。
- **TUI 交互：**验证更多 TUI 的触摸行为，扩展远端鼠标拖动与文本选择。
- **文字能力：**评估替换逐字位图方案，支持 Unicode 塑形、组合字符和连字。

详细范围与当前欠缺见 [后续计划](docs/后续计划.md) 和 [性能阶段准备](docs/性能阶段准备-20261112.md)。

## 功能

- SSH 连接（JSch），公钥与密码双认证，支持 ed25519 主机密钥
- 标准 SSH 本地 / 远程端口转发（-N、-L、-R）：表单与命令两种写法互转，状态卡显示连接情况；复用已保存主机的认证与指纹校验
- 连接前确认服务器 SHA-256 指纹；保存的主机公钥变化时阻止连接，支持查看 / 复制公钥及移除旧记录后重新确认
- 保存密码使用 Android Keystore + AES-GCM 保护；自动迁移旧明文配置，解密失败保留记录并要求重新输入
- 密钥与账户管理：多密钥生成（RSA/ECDSA）、私钥导入（OpenSSH/PEM）、公钥导出与主机独立认证绑定
- 终端仿真基于 libvterm（JNI）
- 位图字体渲染 + 行位图缓存 + 脏行追踪，按终端滚动区域复用缓存
- 中文按 2 格对齐
- 方块元素（U+2580–259F）按整数格子边界程序绘制，像素 logo、进度条与图表无拼接缝
- 滚动按终端模式分流：鼠标上报开启时发送滚轮，备用屏幕回退为方向键，普通 shell 查看本地历史
- 本地历史支持惯性滚动、滚动条、持续输出时保持阅读位置，以及一键回到底部；每个会话最多 4096 行 / 16 MiB
- 轻点支持鼠标的 TUI 发送真实点击；普通 shell 轻点弹键盘，长按保留为本地选择
- 捏合时逐帧调整实际字号和行列数，松手后恢复行缓存
- 长按选择连续文本，浮动菜单复制 / 全选 / 粘贴；选择期间保留画面快照，不向 tmux 发送鼠标事件
- 图形化快捷键布局：点选替换、拖动 / 按钮排序、增删按键和行；默认提供 Tab，保留旧自定义配置
- 上下左右快捷键支持长按连续触发；按下立即响应，抬手、滑出按键或切换会话即停止
- Pixel 风格界面：跟随系统深浅色与 Android 12+ 壁纸取色（主页全页；终端工具栏、快捷键、侧栏和弹窗取深色方案）；大标题、首字头像、圆角分组、独立密钥管理与全屏编辑页，支持未保存更改保护
- 连接中 / 失败 / 断开时终端底部覆盖显示状态卡片，不改变行列；断开后保留最后画面，可原位一键重新连接
- 自适应启动图标与 Android 13+ 主题图标；关于页链接作者 GitHub、源代码与版本发布
- 系统文件选择器导入私钥，也可粘贴；自动识别加密状态，后台校验并保留原有加密保护
- 终端固定深色；工具栏支持显示 / 隐藏扩展按键，键盘按钮支持切换输入法
- 白色实心光标，中文双宽字符上的光标覆盖两格，光标内文字保持可读
- 多会话：左侧抽屉覆盖显示，点按切换、长按 / 更多菜单管理；不常驻占用终端高度，同一主机可独立连接多次；主页显示运行中 / 已断开的会话数
- 终端内直接选择主机新建连接，取消认证保留当前会话；通知返回最近使用的会话
- 根据远端模式使用 bracketed paste，粘贴标记与正文保持发送顺序
- 前台服务持有 SSH 和终端；返回主页、重建界面保留连接，断线后保留最后画面
- 后台保活设置：常驻通知、可选 CPU / Wi-Fi 休眠锁、电池优化与厂商后台设置入口；SSH 每 30 秒发送保活探测

**0.4.8** 增加端口转发：表单 / 命令双模式、独立后台服务与可选开机恢复；修正 ColorOS 后台权限引导；精简全应用提示文案。用法、测试与恢复限制见 [SSH 转发与后台权限](docs/SSH转发与后台权限-0.4.8.md)。
**0.4.7 预发布** 修复方块字符（Claude Code logo 等）的 1px 拼接缝；详见 [方块元素拼缝](docs/方块元素拼缝-0.4.7.md)。
**0.4.6** 打磨界面与体验：连接状态卡片与原位重连、终端外围壁纸取色、启动图标与关于页；详见 [界面与体验打磨](docs/界面与体验-0.4.6.md)。
GitHub Actions 运行主机回归、lint、API 34 模拟器截图流程，并首次在设备上运行仓库自带的 Android 回归（含 Keystore 与主机指纹持久化），全部通过。
0.4.5 的主机身份校验、公钥管理和保存密码保护见 [主机信任与密码保护](docs/主机信任与密码保护-0.4.5.md)；
0.4.4 的 UTF-8 分包修复和固定回放工具继续保留，测量边界见 [基准说明](benchmarks/README.md)。
模拟器不等于真机：手势、取色和后台保活仍需真机验收；强行停止 / 进程被杀后需重新连接。
方向键长按行为与验收边界见 [方向键长按连发](docs/方向键长按连发-0.4.3.md)。
会话侧栏、快捷键与点击兼容见 [0.4.1 说明](docs/会话侧栏与快捷键-0.4.1.md)。
此前历史滚动实现见 [触摸与多会话改进](docs/触摸与多会话改进-20261102.md)。
后台服务设计见 [多会话与终端显示修复](docs/多会话与终端显示修复-20261024.md)。

## 快速开始

需要 JDK 21、Android SDK（platform 34 / build-tools）、NDK。

```bash
export JAVA_HOME=/path/to/jdk21
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

树莓派本机使用 Debian 的 AOSP 14 aapt2，请为上述 Gradle 命令加上
`-Pandroid.aapt2FromMavenOverride=/usr/bin/aapt2`。

商店候选构建需要官方 aapt2 和 Android SDK Platform 36。

```bash
gradle -PstoreBuild :app:bundleRelease :app:assembleRelease :app:lintRelease
```

应用的「设置 → 关于 → 隐私政策」可以离线阅读正文。如果已有公开政策页，可传入
`-PprivacyPolicyUrl=https://example.com/privacy`，在同一对话框添加网页入口。构建产出的 AAB 和 APK 需要由发行方使用商店签名配置签署。常规 `assembleRelease`
仍使用旧签名配置，可为既有安装提供更新。

树莓派等低配机器可交给 GitHub Actions（`.github/workflows/android.yml`）：每次推送构建并在模拟器中截图，
日志与截图推送到 `ci-results` 分支；推送 `v*` 标签时用仓库 secret `DEBUG_KEYSTORE_BASE64` 签名，
核对证书与上一版一致后发布 prerelease。

本地回归与本次修复说明见 [tests/host/README.md](tests/host/README.md) 和
[修复记录](docs/修复记录-20261016.md)。
逐帧文字缩放见 [0.1.2 修复记录](docs/缩放修复-0.1.2.md)。
密钥与账户管理见 [密钥与账户管理说明](docs/密钥与账户管理.md)。
当前界面与导入流程改动见 [Pixel 界面与密钥导入](docs/Pixel界面与密钥导入-20261018.md)。
下一阶段需求见 [后续计划](docs/后续计划.md)。

## 项目结构

```
app/src/main/java/dev/northwind/bakassh/
├── HostListActivity.java   主机列表、密钥、设置与编辑流程
├── EditorDialog.java       全屏编辑页与未保存更改保护
├── PrivateKeyImport.java   私钥文件读取与解析校验
├── MainActivity.java       终端界面：SSH、输入、滚动、缩放、选择复制
├── SessionService.java     前台服务、会话列表、通知与休眠锁
├── SessionDrawer.java      覆盖式会话侧栏与共用的会话卡片
├── SessionSwitcher.java    主页会话总览与共享管理操作
├── TerminalSession.java    独立 SSH / 终端生命周期与顺序 IO
├── TerminalView.java       渲染器（位图字体 + 行缓存 + 脏行）
├── TerminalSelection.java  连续文本选择与复制快照
├── NativeTerm.java         libvterm 的 JNI 声明
├── SshTransport.java       JSch 传输
├── HostKeyTrust.java / KnownHostsStore.java / HostKeyDialogs.java
├── KeystoreSecrets.java / SecretBox.java   保存密码的加密保护
├── ExtraKeysEditor.java    图形化快捷键编辑与预览
├── KeyLayout.java / ExtraKeys.java / TerminalKeys.java
├── HostStore.java / Host.java
└── KeyManager.java         本机密钥对
app/src/main/java/org/connectbot/   从 ConnectBot 引入的数据层
app/src/main/cpp/libvterm/          终端仿真（neovim 分支）
app/src/main/cpp/libvterm_jni.c     JNI 桥
app/src/main/assets/fonts/          渲染用字体
```

## 依赖与来源

| 依赖 | 用途 | 许可证 |
|---|---|---|
| [libvterm](https://github.com/neovim/libvterm)（neovim 分支） | 终端仿真 | MIT |
| [ConnectBot](https://github.com/connectbot/connectbot) v1.9.13 | 主机/公钥/known_hosts 数据层 | Apache-2.0 |
| [JSch](https://github.com/mwiede/jsch) | SSH 传输 | BSD 风格 |
| [eddsa](https://github.com/str4d/ed25519-java) | 原有 EdDSA 依赖 | CC0 1.0 |
| Bouncy Castle bcprov | JSch 在 Android 上的 Ed25519 签名与 PKCS8 密钥派生 | MIT |
| Cascadia Mono（Windows Terminal 默认字体） | 拉丁字形 | SIL OFL 1.1 |
| Noto Sans Mono CJK SC | 中文与等宽网格 | SIL OFL 1.1 |
| AndroidX / Material Components | 界面 | Apache-2.0 |

## License

MIT License © 2026 Zhang Feng
