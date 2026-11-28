sshterm 中的第三方代码归属
==========================

## ConnectBot（主机/密钥管理数据层与界面）

本工程 `app/src/main/java/org/connectbot/` 与 `app/src/main/java/org/keyczar/` 下的部分源码
拷贝自 ConnectBot v1.9.13（最后一个纯 Java 版本）：

    https://github.com/connectbot/connectbot/tree/v1.9.13

    Copyright 2007-2023 Kenny Root and others
    Licensed under the Apache License, Version 2.0
    http://www.apache.org/licenses/LICENSE-2.0

选用 v1.9.13 的原因：本工程是纯 Java 项目，不含 Kotlin / Compose，因此取 v1.9.13 ——
它是 Java + XML 布局 + SQLite 的最后形态；v1.10.0 起 ConnectBot 转向 Kotlin + Jetpack Compose + Hilt。

已就地修改的部分：
- `org/connectbot/bean/HostBean.java`：去掉对 `org.connectbot.transport.TransportFactory`
  的依赖（我们不用它的传输注册表），改为本地 `defaultPortFor(protocol)`。
- `org/connectbot/util/PreferenceConstants.java` 等如与上游不一致，以本仓库为准。

未被拷贝的部分：ConnectBot 的终端渲染层（termlib / TerminalView）与 SSH 传输层
（`org.connectbot.transport.*`、`org.connectbot.service.TerminalManager`）——
本工程用自己的 libvterm JNI + 位图字体渲染器（`TerminalView.java`）与 JSch 传输
（`SshTransport.java`）替代。

## 字体

- `assets/fonts/CascadiaMono.ttf` —— Windows Terminal 的默认字体
  （Cascadia Code 项目，SIL Open Font License 1.1）。
- `assets/fonts/NotoSansMonoCJKsc-Regular.otf` —— Noto Sans Mono CJK SC
  （SIL Open Font License 1.1）。

## libvterm

`app/src/main/cpp/libvterm/` —— MIT License，取自 neovim 的 libvterm 分支。

## Bouncy Castle

bcprov-jdk18on 1.79 用于 JSch 在 Android 上的 Ed25519 签名与密钥派生。
采用 MIT 许可证；版权及许可全文随 APK / 源码一并保留在
`app/src/main/assets/licenses/bouncycastle.txt`，内容来自依赖本身的 `org.bouncycastle.LICENSE`。

## JSch 与 EdDSA

- JSch 0.2.26（mwiede 分支）采用 BSD 风格许可，许可正文随 APK 一并保存在 `assets/licenses/jsch.txt`。
- net.i2p.crypto:eddsa 0.3.0 采用 CC0 1.0，许可正文见 `assets/licenses/eddsa.txt`。

## 关于页彩蛋音效

`baka_egg.ogg` 使用 Open JTalk 的 Nitech JP ATR503 M001 音色合成，并经过变速和剪辑。
该音色由名古屋工业大学与东京工业大学提供，采用 [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/)。
音色来源为 [Open JTalk](https://open-jtalk.sourceforge.net/)。
