# AGENTS.md

**Awesome Console X** 是 IntelliJ Platform 插件，将 Run/Debug Console 和 Terminal 中的文件路径、URL、Java 类名转换为可点击的链接。

源码与测试位于 `src/{main,test}/java/awesome/console/`。按任务从下列入口阅读，具体行为查对应测试。

## 架构与入口

### 控制台：识别 → 解析 → 跳转

- **入口**：[plugin.xml](src/main/resources/META-INF/plugin.xml) 注册 `AwesomeLinkFilterProvider`。每个项目复用一个 `AwesomeLinkFilter`，项目关闭时释放。
- **识别**：`AwesomeLinkFilter.applyFilter` 从原始行提取文件和 URL，`match/` 保存匹配内容与位置。
- **解析**：文件先按原路径解析，再按需查询项目缓存。精确相对路径可结合包根目录解析；截断路径在缓存无法确定目标时才回退到磁盘搜索。
- **跳转**：`util/HyperlinkUtils` 构造链接与样式，`*HyperlinkInfo` 负责打开目标或让用户选择。不要把点击行为写进 Filter。

### 设置与索引：应用级配置，项目级缓存

- **配置**：`config/AwesomeConsoleDefaults` 定义默认值，`AwesomeConsoleStorage` 持久化，`AwesomeConsoleConfigForm` 展示。状态名、存储文件和设置页 ID 必须与上游插件隔离。
- **变更**：`AwesomeConsoleConfig.apply` 校验、写回并从存储刷新表单，通过 MessageBus 通知各项目。`AwesomeLinkFilter.configChanged` 根据 `ConfigChangeType` 决定是否重建索引。
- **索引**：`AwesomeLinkFilter` 负责异步重建和 VFS（虚拟文件系统）增量更新。`IndexManagementService` 协调设置页的重建与清理，进度和结果以 Filter 为准。

## 关键约束

- **误链比漏链更严重**：保留原文偏移，避免链接重叠；目标有歧义时提供选择或不成链，不能默认取第一个。
- **匹配热路径**：复用启用 `UNICODE_CHARACTER_CLASS` 的路径和 URL 正则，`Matcher` 用 `ThreadLocal`，避免灾难性回溯。
- **磁盘回退**：限制搜索预算，遵守项目内容根、排除目录和忽略规则，不沿目录符号链接越界。预算耗尽不等于未命中，不能据此缓存结果。
- **线程与锁**：禁止在 EDT（UI 线程）全量索引、递归扫盘或等待重建。后台同步重建须有超时。锁外构建、短写锁换表；持缓存读锁时不得升级写锁或进入 `ReadAction`。
- **缓存一致性**：重建期间保留 VFS 增量；清空、释放或代次变化后，旧任务不得写回。`whenCacheReady()` 只等待或返回结果，不触发重试。
- **异常**：所有 `catch` 先调用 `ExceptionHandling.rethrowIfExceptionMustNotBeLogged(e)`，不得吞掉平台取消信号。索引失败统一由 `ExceptionHandling.logIndexingFailure` 分类记录。
- **设置页**：`.form` 由 Gradle 插桩，对话框用 IntelliJ `Messages`。启用忽略模式时正则不能为空；关闭时允许留空，但修改后的非空正则仍须合法。

## 修改与验证

- 只改任务相关代码，保留已有改动，不顺手拆分 `AwesomeLinkFilter`。注释用简体中文。
- 使用 JUnit 4；平台测试继承 `BasePlatformTestCase`。新增匹配格式同时覆盖应链和不应链，改正则必跑 `./gradlew test --tests awesome.console.AwesomeLinkFilterTest`。
- 索引变更同时检查 `AwesomeLinkFilterTest` 和 `AwesomeConsoleConfigTest`；跨模块改动运行 `./gradlew test`。`IntegrationTest.main` 仅供手动验证。
- 用户可见行为变更同步 [USAGES.md](USAGES.md)；环境与构建见 [GUIDE.md](GUIDE.md)。本文只维护架构边界和长期约束。
- 发版只在 [gradle.properties](gradle.properties) 更新 `pluginVersion`，按相对上一发布分支的提交，在 `plugin.xml` 的 `change-notes` 顶部追加英文说明。
