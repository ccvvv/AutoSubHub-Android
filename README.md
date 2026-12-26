# AutoSubHub Android

[简体中文](README.md) | [English](README_EN.md)

AutoSubHub Android 是配套的原生 Android 客户端，用于加载云端候选节点、在手机真实网络环境中分阶段测试节点，并通过 SSH 上传测试回执。

## 核心运行环境

- 使用官方 [SagerNet/sing-box](https://github.com/SagerNet/sing-box) Android ARM64 核心，当前项目固定版本为 v1.14.11。
- CI 下载官方 Android ARM64 核心，并在打包前校验固定的 SHA-256。
- APK 内置核心文件。首次使用时，App 将其复制到应用私有目录，并通过 Android linker64 启动；不需要 Termux，也不需要运行时下载核心。
- APK 仅打包 `arm64-v8a`。
- 上游许可证随 APK 一同提供。

## 手机测速流程

正式测速按顺序执行。每一阶段只处理上一阶段通过的节点：

1. 下载候选 YAML 和 manifest，并验证快照完整性。
2. 对完整候选列表执行 TCP 预检测。
3. 按批次加载候选节点；每个运行批次使用一个 sing-box 进程。
4. 通过 sing-box 实际代理进行节点验证。
5. 应用站点检测：最多检查 9 个目标，至少 3 个成功后通过。
6. 流媒体检测：最多检查 6 个服务，至少 1 个确认成功后通过。
7. 最后执行官方 sing-box Network Quality 检测，针对当前节点的准确 outbound 测量空闲延迟、下载/上传容量、RPM 和准确度等级。
8. 保存测试回执及批次检查点，随后进入 SSH 上传和远端回执核验流程。

Network Quality 是手机端最终测试阶段；它不同于已取消的云端 BNST/吞吐量测试。当前手机端流程不再额外执行旧的固定大小下载测试。

TCP 预检测并发配置范围为 1–300；运行时 worker 并发配置范围为 1–20。这些是配置范围，不代表所有设备都能持续达到最大并发。

## 协议转换

当前转换器支持 Shadowsocks（包括列出的 2022 加密算法）、Trojan、VLESS、VMess、Hysteria2 和 TUIC。适用的 TCP、WebSocket、gRPC 传输方式，以及 VLESS Reality 和受支持的 Shadowsocks 插件会按实现进行映射。

不支持的协议、传输选项或不可用的链式代理依赖会按节点报告转换失败，不会静默改写成其他协议，也不会因此使同批次其他可转换节点全部失败。这不代表支持所有 Clash/Mihomo 扩展。

## 配套后端与订阅

本 App 是 [AutoSubHub 云端后端](https://github.com/ccvvv/AutoSubHub) 的手机测试与回执上传客户端。候选订阅、最终订阅格式及公开凭据风险，请查看后端仓库说明。

- [候选订阅（测试输入）](https://raw.githubusercontent.com/ccvvv/AutoSubHub/published-subscriptions/candidate/subscription.yaml)
- [最终 Clash/Mihomo 订阅](https://raw.githubusercontent.com/ccvvv/AutoSubHub/published-subscriptions/final/latest.yaml)
- [最终 sing-box 订阅](https://ccvvv.github.io/AutoSubHub/final/latest-singbox.json)

候选订阅不是最终可用节点列表；手机测试回执也不是订阅文件。

## AI 协作说明

本项目在开发、代码分析、问题排查、文档编写和维护过程中使用了 AI 辅助工具。

AI 用于提高开发效率、辅助分析和优化实现方案。项目的架构设计、技术决策、代码变更审查及实际设备运行验证由项目维护者负责。

## 验证与 CI

CI 执行 Kotlin 单元测试、使用官方 sing-box CLI 校验生成的批次配置、构建 APK、检查内置核心资源，并验证 APK 签名证书。

CI 构建成功不等于目标手机上的核心一定能正常启动，也不等于真实代理请求和各项网络检测已经在该设备上通过。设备兼容性应以实际安装和手机端运行结果为准。

## 已知限制

- 当前 APK 仅面向 ARM64 Android 设备。
- 不支持的节点协议和传输选项会按节点报告转换失败。
- Android 可能因后台进程管理、内存压力或厂商电池策略而中止任务。
- 长时间任务可能因 App 进程被系统终止或设备重启而中断；恢复能力取决于任务状态及本地数据是否已持久化。
- 如果回执上传或远端核验失败，App 应保留尚未确认的批次以便重试。若需要保留待重试数据，请勿在批次未完成时清除 App 数据或卸载 App。
- 测速表现受设备温度、内存、网络和运行环境影响；并发配置不等于持续性能保证。

## 开发与维护文档

- [贡献指南](CONTRIBUTING.md)
- [架构与数据流](docs/architecture.md)
- [运行时执行验证](docs/runtime-execution.md)

## 第三方许可

APK 内包含 sing-box v1.14.11 上游许可证。重新分发本应用前，请阅读上游项目源码及许可证。
