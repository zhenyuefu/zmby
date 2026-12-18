# 开发约定

zmby 是 Kotlin + Jetpack Compose 的 Android TV Emby 多服务器客户端，播放委托给 Zidoo 系统播放器。先读 [README](README.md) 了解功能边界，再读[开发指南](docs/DEVELOPMENT.md)了解构建与本地 mock。

## 构建与验证

- JDK 21、Android SDK Platform 36；使用仓库 Gradle Wrapper。`mise.toml` 是可选的 macOS 工具链配置。
- 常规检查：`./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease`。按改动选择相关任务；不要把缓存命中写成新完成的真机验证。
- `python3 -I tools/mock_emby.py --multi` 提供不需要真实凭据的演示服务器。假 Zidoo 播放器只安装到模拟器，不安装到真实盒子。
- 遥控器走查前确认前台 App 与焦点，截图和日志只能使用 mock 或已脱敏内容。

## 实现边界

- 所有条目引用保留 `serverId + itemId`，播放与进度回传必须落到对应服务器。跨服合并优先外部 ID，歧义时保守处理。
- 网络、数据库与文件 I/O 放后台；解析、合并、排序与拼音计算不占主线程。界面优先订阅本地缓存，后台刷新。
- Compose 列表提供稳定 key 与 contentType，保留遥控焦点和返回位置。不要在组合阶段执行大列表计算。
- 修改 Room schema 时更新导出的 `app/schemas/` 并验证迁移；不要用清库代替迁移。
- 不把设备固件行为、模拟器结果、设计目标混写成已验证功能。字幕、302 换链和高码率能力需说明证据范围。

## UI 设计与同步

- Google Stitch 是 zmby 的视觉设计画布。每次涉及 UI 的改动都必须在同一任务中同步更新对应的 Stitch 设计稿，包括电视端、手机和网页端的布局、样式、文案、交互状态及遥控焦点变化。
- 开工前从本地 Agent Notes 的 `.agents/notes/topics/tv-ui/specification.md` 找到私有画布，核对现有画板和 `DESIGN.md`。优先更新原画板，新增页面或状态放入对应分组。共用样式变更同步更新设计系统。只使用 mock 或脱敏内容，区分设计提案和已实现界面。
- **Codex 负责需求与交互。** 向 Stitch Agent 提供用户目标、使用场景、信息层级、关键状态、交互规则、设备限制和验收标准，附上设计系统与相关参考画板。除用户要求和已有规范外，给 Stitch Agent 留出布局与视觉探索空间。
- **Stitch Agent 主导视觉设计与迭代。** 新页面、新状态和已有界面的视觉调整都要实际调用 Stitch Agent，由它设计布局、组件、样式和视觉层次。新功能或重大改版可让它探索多个方向，再按同一组验收标准比较。不得用手写 HTML/CSS 后上传画布的方式代替 Stitch Agent 设计。
- **Codex 负责评审、验收与实现。** 检查设计一致性、可用性、遥控焦点、触控适配和技术可行性，把具体问题反馈给 Stitch Agent 继续迭代。以验收后的 Stitch 画板为准实现代码，可手写交互原型验证流程。实现中需要调整视觉方案时，回到 Stitch Agent 迭代并同步画板。
- 交付前从 Stitch 回读变更，检查布局和关键状态，报告更新的画板及验证范围，明确区分 Stitch Agent 生成的设计和 Codex 编写的原型或代码。无法调用 Stitch Agent 或读写画布时，明确列出未完成的设计或同步项。仓库不维护重复画板，公开源码不包含私有画布链接。

## 公开内容与安全

- 不提交真实服务器地址、账号、令牌、签名直链、设备备份、私钥、签名库、原始日志、第三方 APK 或反编译源码。
- 示例使用 mock、回环地址或保留示例域名；公开截图须经授权并隐藏真实服务器名称、地址与凭据；第三方影视配图保留其归属。添加依赖时核对许可证并更新第三方声明。
- 项目采用 GPL-3.0-or-later。pinyin4j 按源码 GPL-2.0-or-later 声明处理，不根据其 POM 的 BSD 字样省略 GPL；内含 Sparta 保留 LGPL 声明。分发 APK 时同步提供对应源码和必要许可材料。
- 凭据不进日志；新增 URL / 请求头格式需检查 `log/Redactor.kt` 是否覆盖。报告问题前仍需人工检查日志。
- `.gitignore` 不能清除已跟踪内容或旧历史。公开前检查拟发布文件与历史，不把本地工作区整体推到公共远端。
- `tools/export_public.py --output <新目录>` 生成受控的公开源码副本及 SHA-256 清单；维护该脚本的文件白名单。公开副本不包含本地 Notes 或旧版本历史。
- release 使用 `ZMBY_SIGNING_PROPERTIES` 指向仓库外的发布签名配置；未配置时生成 unsigned APK，不回退到 debug 签名。发布前用 apksigner 校验，并保持后续版本使用同一密钥；密钥与密码单独备份。

## 本地版本控制

保留已有用户修改，先检查 Git 状态与工作区。存在 jj 时核实 `jj workspace root` 与 Git 根目录一致，再创建本次独立 change；不在未被 jj 管理的 Git worktree 中运行写入 jj 命令。并行写入使用独占 workspace，不改写他人 change 或检查点。公开源码副本可使用普通 Git，无需安装 jj。

<!-- agent-notes:begin -->
## Agent Notes

本地开发仓库若包含 `.agents/notes/`，其文档、计划、调研、分析、设计、指南和决策由其中的 README 统一治理；公开源码副本不包含这些本地记录。公开使用与开发说明维护在根目录 README 与本文件，构建、测试和贡献不依赖 Context Engine。

- 非平凡改动在同一变更中更新其权威正文；已有归属就更新，不额外创建重复 ADR。
- 本地可用时先用 CE type=note / `node .agents/bin/agent-notes.js related <关键词>` 检索，read 核验后确定归属。
- 按用途选 kind；proposal 写方案取舍，plan 仅在需独立跟踪任务时拆分并引用方案，小主题不强制拆分。
- 保持证据范围与实现状态区别，归档和 rejected 决策冻结。修改本地 Notes 后，结束前 `node .agents/bin/agent-notes.js verify` 必须通过。
<!-- agent-notes:end -->
