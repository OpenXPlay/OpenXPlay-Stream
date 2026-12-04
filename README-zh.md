<p align="center"><a href="README.md">English</a> · <b>简体中文</b></p>

# OpenXPlay-Stream

[OpenXPlay](https://github.com/OpenXPlay/OpenXPlay) 中继的输出端。Stream 从中继接收投屏会话（视频、音频、触控和按键），交给车机上已有的软件，车机无需安装任何软件：

| 输出 | 车机使用 | 触控 | 状态 |
| --- | --- | --- | --- |
| Web | 车机浏览器：H.264 经安全 WebSocket 传输，由 WebCodecs 解码 | 支持 | 开发中 |
| MyLink | 部分车机内置的互联功能，经 Wi-Fi 连接 | 支持 | 实验性 |
| Cast | 投屏接收端（DLNA） | 不支持 | 计划中 |

每个输出只与 OXP-Stream 模型交互，或在进程内，或通过 Stream 传输协议。输入与输出互不依赖，因此同一套输出可服务所有中继。CarPlay 输入由 [OpenXPlay Relay](https://github.com/OpenXPlay/OpenXPlay-Relay) 提供。

## 目录结构

模型和各输出按运行时分别实现，共三套；共享的协议测试向量让三套实现保持一致。

| 目录 | 语言 | 内容 | 使用方 |
| --- | --- | --- | --- |
| [`kotlin/`](kotlin) | Kotlin/JVM（Gradle） | `core`（会话模型和 hub）、`wire`（传输协议编解码）、`web-server`、`clink`（MyLink 输出）、`tools/`（回放、开发用中继、模拟车机） | Android 中继应用 |
| [`rust/`](rust) | Rust（Cargo） | `oxp-core`、`oxp-wire`、`oxp-web`、`oxp-clink`、`oxp-media`、`oxp-link-linux`（通过 BlueZ 和 NetworkManager 建立 MyLink Wi-Fi 连接）、`oxp-bin`（`oxp-relay` 输出进程） | Linux 中继 |
| [`web/`](web) | TypeScript（Vite） | `receiver/`（车机浏览器打开的页面）、`protocol/`、`shared/`、`probe/`（解码器能力探测） | 由两种中继提供 |
| [`spec/vectors/`](spec/vectors) | 数据 | 传输协议和 Web 协议的测试向量 | 三套实现的测试 |

## 构建与测试

| 部分 | 要求 | 命令 |
| --- | --- | --- |
| Kotlin | JDK 17 | `cd kotlin && ./gradlew test` |
| Rust | Rust 稳定版 | `cd rust && cargo test --workspace` |
| 面向 aarch64 Linux 的 Rust | `rustup target add aarch64-unknown-linux-musl`、`llvm-tools`、clang | `rust/scripts/build-aarch64.sh` |
| Web 接收端 | Node.js 20.19+ 或 22.12+ | 在 `kotlin/web-receiver` 和 `rust/web-receiver` 中分别运行 `npm ci && npm test && npm run build`（输出在各自的 `dist`） |

Android 中继打包 `kotlin/web-receiver/dist`，Linux 中继打包 `rust/web-receiver/dist`，请先构建对应的接收端，再构建中继。两份接收端是相互独立的代码。

## 参与贡献

贡献须遵循 [OpenXPlay 贡献者许可协议](https://github.com/OpenXPlay/OpenXPlay/blob/main/CLA.md)（协议文本为英文）。在任意一个 OpenXPlay 仓库的 pull request 里按提示回复一次即可，之后所有仓库的 CLA 检查都会通过。

## 许可证

本项目采用 [GNU Affero General Public License v3.0 (AGPLv3)](./LICENSE) 授权，仅限第 3 版。

本项目适用依据 AGPLv3 第 7 条设定的附加条款。修改版本必须在相应的法律声明中，以及用户界面中任何显著的“关于”、法律、页脚或署名位置，保留署名声明 `Powered by OpenXPlay.`，并附上指向原项目的可见链接：<https://github.com/OpenXPlay/OpenXPlay-Stream>。详见 [NOTICE](./NOTICE)。

如果贵组织的政策不允许使用 AGPLv3 许可的软件，或你希望免于履行 AGPLv3 的开源义务，请联系：[support@openxplay.org](mailto:support@openxplay.org)

CarPlay 为 Apple Inc. 的商标。OpenXPlay 为独立项目，与 Apple 不存在隶属、认可或认证关系。

MyLink 和 MyLife 是 OpenXPlay 自己的连接方式，只有一部分功能恰好能和部分车机自带的 CarLink、CarLife 互联功能配合使用，属于部分兼容，并非完整支持，效果也远不如安卓手机上的原生支持。OpenXPlay 是独立项目，与这些功能的厂商和组织没有任何关联，也未获得其认可或认证。CarLink、CarLife 等名称归各自权利人所有。

商标声明：Apple、iPhone、CarPlay、AirPlay、Siri、TestFlight、Apple Music、Bonjour、Mac、Safari 和 Xcode 是 Apple Inc. 在美国及其他国家和地区注册的商标。App Store 是 Apple Inc. 的注册服务商标。iOS 是 Cisco 的商标或注册商标。Android 和 Google 是 Google LLC 的商标。CarLink、CarLife、特斯拉（Tesla）、DLNA、Bluetooth、Wi-Fi、微信、微信支付、Telegram、网易云音乐、高德地图、蔚来、零跑、本田、荣威、小鹏、名爵、长城汽车、吉利、马自达、极氪，以及文中提到的其他汽车品牌、车型名称、App 名称和第三方标识，均为其各自权利人的商标或注册商标。OpenXPlay 是独立项目，与上述公司和组织没有任何关联，也未获得其认可、赞助或认证；文中提及这些名称仅用于说明兼容性。
