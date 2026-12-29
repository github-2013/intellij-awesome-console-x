# Awesome Console X - 使用场景与配置指南

以下展示了插件的完整配置说明和不同开发场景中的实际效果，帮助您快速了解和使用插件。

---

## 配置指南

通过 `Settings → Other Settings → Awesome Console X` 打开配置面板。

升级提示：Awesome Console X 现在使用独立配置文件 `awesomeconsolex.xml`。从使用旧配置文件的版本升级时，不会自动导入旧设置，请在设置页重新应用个人偏好。

### General Settings（通用设置）

| 配置项 | 说明 | 默认值 |
|--------|------|--------|
| **Limit line matching by** | 长度必须为正整数，加载配置时遇到非正值会恢复默认值。未开启分块时，只匹配上限内的完整内容；如果上限落在 URL 中间，不会把截断的部分变成链接 | ✅ 开启，1024 字符 |
| **Match lines longer than the limit chunk by chunk** | 仅在开启行长度限制时生效。开启后继续匹配超长行，分块边界会向后延伸到空白或双引号等分隔处，让跨块的 URL 保持完整 | ❌ 关闭 |
| **Show notifications** | 控制插件是否在 IDE 中显示通知消息（如索引完成、错误提示等）。关闭后所有插件通知将被静默 | ✅ 开启 |

### Match Settings（匹配设置）

| 配置项 | 说明 | 默认值 |
|--------|------|--------|
| **Match URLs** | 支持 `http(s)`、`ftp`、`file`、JetBrains IDE URL 等协议。启用时，网络地址中的文件名（如 `https://a.org/?package.json`）不会单独链接到本地文件。`file:` 仍优先使用文件跳转 | ✅ 开启 |
| **Match file paths** | 是否匹配控制台输出中的文件路径。支持 Unix/Windows 路径、相对/绝对路径、带行列号的路径等多种格式。关闭后文件路径将不再生成超链接 | ✅ 开启 |
| **Match Java-like Classes** | 是否匹配 Java 风格的完全限定类名（如 `com.example.MyClass`）。关闭后完全限定类名不生成超链接。此选项依赖于"Match file paths"开启 | ✅ 开启 |
| **Resolve paths relative to package.json modules** | 面向 monorepo：把每个含已索引 `package.json` 的工作区包目录也当作相对路径的解析根，使 tsc、eslint、vitest 在包内运行时输出的包相对路径和指向兄弟包的 `../` 路径成链。`node_modules` 里的依赖包、被 **Ignore matches** 排除的 `package.json` 不算包根；解析顺序与多处命中的处理见[路径解析规则](#路径解析规则)。关闭后只对齐项目根、content root、source root。切换开关、新增或删除 `package.json` 后立即生效，无需重建索引。此选项依赖于"Match file paths"开启 | ✅ 开启 |
| **Each hyperlink matches at most _N_ results** | 一个引用命中多个文件时，选择列表最多列出 _N_ 项，可避免列表过长并提升性能；哪些情况会命中多个文件见[路径解析规则](#路径解析规则)。_N_ 为 1 时无法列出选择，命中多个文件的引用不成链，不会默认打开其中一个；只命中一个文件的引用不受影响。此选项依赖于"Match file paths"开启 | ✅ 开启，100 个 |
| **Ignore matches** | 用正则表达式排除匹配项，命中的内容不生成超链接。支持标准 Java 正则语法和 Unicode 字符类。正则同时作用于控制台中的原始路径文本，以及建索引时的文件名和项目相对路径，因此 `^node_modules/` 不会挡住 `./node_modules/...`、绝对路径和嵌套的 `node_modules`，需要匹配任意层级时改为 `(^\|[/\\])node_modules[/\\]`。不带锚定时按子串匹配，`build` 也会挡住 `build.gradle.kts`，目录建议写成 `^(node_modules\|build\|dist)/`。`./`、`../`、`"./"` 这类纯相对路径符号由插件内置规则始终忽略，不受此选项影响。此选项依赖于"Match file paths"开启 | ✅ 开启，`^node_modules/` |

忽略正则在启用时不能为空，关闭时允许留空，修改后的非空表达式仍须合法。对超长 URL，若忽略正则反复回溯超过匹配预算，插件会跳过该地址，继续处理后面的链接。

### Advanced Settings（高级设置）

| 配置项 | 说明 | 默认值 |
|--------|------|--------|
| **Fix "Choose Target File" popup** | 修复 IDE 在点击超链接时可能弹出"选择目标文件"对话框的问题。该问题已在 2021.2.1 ~ 2023.2.3 版本中验证。如果你的 IDE 版本较新且未遇到此问题，可以关闭 | ✅ 开启 |
| **Non-text file types** | 用系统默认程序打开这些扩展名的文件。以逗号分隔，保存时转为小写、去除首尾空白和重复项，清空后保留空列表。切换开关或修改列表只改变打开方式，无需重建索引 | ✅ 开启，`bmp,gif,jpeg,jpg,png,webp,ttf` |
| **Resolve Symlinks** | 是否解析符号链接到实际文件路径。开启后，符号链接将被解析为真实路径再进行匹配。兼容 IDEA Resolve Symlinks 插件（实验性） | ❌ 关闭 |
| **Preserve ANSI color** | 默认在匹配时忽略 ANSI 颜色码，文件路径和 URL 的高亮及点击范围仍对应原文。开启后直接匹配含颜色码的原文，插在地址中间的颜色码可能打断匹配 | ❌ 关闭 |
| **Underline only** | 超链接仅显示下划线效果，不改变文本颜色。适用于希望保持控制台原始颜色方案的用户 | ❌ 关闭 |
| **Hyperlink color** | 为 Run/Debug Console 与新版 Terminal 中的超链接指定颜色（经典 Terminal 不生效）。**Color scheme** 沿用 IDE 配色方案的超链接颜色，色板只读显示该颜色；**Custom** 使用色板所选颜色（初始为 `#589DF6`），改文字颜色，配色方案带下划线时下划线同色；与 Underline only 同时开启时只改下划线颜色。已访问与未访问链接同色。Apply 后只对之后的输出生效 | Color scheme |

### File Index Management（文件索引管理）

| 配置项 | 说明 |
|--------|------|
| **Index Status** | 显示已索引文件数和缓存规模，悬停可查看上次重建时间与耗时。重建失败后显示 `Error`，若仍使用上一次成功的索引则标注 `Stale`。重新打开设置页仍可查看错误，直到重建成功或清除索引 |
| **Progress Bar** | 双色进度条：绿色为匹配文件占比，另一色为忽略文件占比。进度条上不显示文字 |
| **Progress Legend** | Rebuild、Clear 同一行右侧的图例，显示匹配/忽略数量与百分比 |
| **Rebuild** | 手动重建文件索引。等待超时不等于重建失败，后台任务仍可继续，设置页会显示最终结果。若重建被取消，保留上一次索引和已有的错误信息，不发送失败通知 |
| **Clear** | 清除文件索引及上次失败状态。清除前已排队的文件变更和未完成的重建不会写回旧结果。需要立即恢复索引时，点击 **Rebuild** |

设置页打开期间也会跟踪后台发起的重建。清理被取消后，设置页会重新读取索引状态。操作期间若项目关闭，插件不会把正常关闭报告为索引故障。

项目内容根或排除目录变更后，旧索引和磁盘搜索范围立即失效，插件会在后台重新建立索引。新范围就绪前，依赖索引或磁盘搜索的链接可能暂时不可用；即使重建失败，也不会恢复已移除的根。

### 推荐配置方案

#### 🚀 大型项目性能优化
1. 开启 **Limit line matching by**，设置合理的行长度（如 512 ~ 1024）
2. 开启 **Each hyperlink matches at most _N_ results**，限制结果数量（如 10 ~ 50）
3. 如果不需要 URL 匹配，关闭 **Match URLs** 可进一步提升性能
4. 开启 **Ignore matches** 排除根目录 `node_modules` 等无关目录

#### 🎯 精确匹配优化
1. 开启 **Ignore matches** 并自定义正则表达式，排除常见误匹配
2. 开启 **Non-text file types** 并根据项目需要添加文件扩展名

#### 🎨 终端美化兼容
1. 如果颜色码插在链接中间，保持 **Preserve ANSI color** 关闭；这只影响匹配，不会改写终端输出
2. 开启 **Underline only** 避免超链接颜色覆盖终端主题配色
3. 需要固定链接颜色时，把 **Hyperlink color** 切到 **Custom**

---

## 使用场景

### 日志文件快速跳转

```java
// Log4j2 配置 - 完全限定类名和行号
<PatternLayout pattern="%d{HH:mm:ss.SSS} [%t] %-5level - %msg (%C:%L)%n"/>

// Logback 配置 - 完全限定类名和行号
<pattern>%d{HH:mm:ss.SSS} [%thread] %-5level - %msg (%class:%line)%n</pattern>

// 控制台输出示例
14:30:45.123 [main] ERROR - Error occurred (com.example.MyClass:42)
```

**效果**: 点击 `com.example.MyClass:42` 直接跳转到 source root 下 `com/example/MyClass.java` 的第 42 行

`%C` / `%class` 需要开启 **Match Java-like Classes**（默认开启），且类所在目录已标记为 source root。请输出完整包名，不要用 `%C{1}` 这类缩写；内部类（如 `Outer$Inner`）不成链。

`%F` / `%file` 只输出源文件名（如 `MyClass.java:42`），不带目录。插件按字面路径解析，纯文件名只对应项目根下的文件，因此这类输出通常不会成链；需要跳转时请改用上面的 `%C` / `%class`。

其他语言同理：Python 用 `%(pathname)s:%(lineno)d`、Go 用 `log.Llongfile`，都会输出完整路径；`%(filename)s`、`log.Lshortfile` 只输出文件名。

### 构建工具集成

#### Maven 构建输出
```bash
[ERROR] /project/src/main/java/MyClass.java:[10,5] compilation error
[WARNING] /project/src/test/java/TestClass.java:[25,12] deprecated API
```

#### Gradle 构建输出
```bash
> Task :compileJava FAILED
/project/src/main/java/MyClass.java:15: error: cannot find symbol
```

#### TypeScript 编译器
```bash
src/components/MyComponent.tsx:42:15 - error TS2345: Argument type mismatch
```

**效果**: 点击文件路径和行号（如 `MyClass.java:[10,5]`、`MyComponent.tsx:42:15`）直接跳转到对应文件的指定行列位置，快速定位编译错误

### 版本控制系统

#### Git 操作输出
```bash
modified:   src/main/java/MyClass.java
renamed:    old/OldClass.java -> new/NewClass.java
deleted:    deprecated/LegacyClass.java
```

已删除的文件（如上面的 `deprecated/LegacyClass.java`）不再存在，不会成链，也不会链到别处的同名文件。`diff --git a/... b/...` 这类带 `a/`、`b/` 前缀的路径不成链。

普通日志、Git 新增/修改/删除摘要和 SVN 状态共用路径识别与查找规则；操作文案不决定是否成链，精确路径对应的当前文件存在即可打开。

双引号中的路径按完整文件名处理，保留空格并支持 UTF-8 八进制字节转义，例如 `"src/\344\270\255\346\226\207.ts"`。无效或未闭合引用不会退回内部片段，也不会转成 Java 类名；引用中的 `.../` 和 `{old => new}` 保持字面含义。行列号写在结束引号后，例如 `"src/file name.ts":12:3`。未引用的空格文件名和补丁前缀映射仍不保证识别。

Windows 上无盘符、无 `/` 的相对引用中，`\040` 等可能同时表示字节转义和数字目录，存在歧义时不成链；明确盘符或 UNC 路径保留反斜杠分隔符。启用行长限制时，超过上限的未引用连续 token 整段跳过，避免切块后误链到路径尾部；完整引号路径可以跨块识别。

#### 其他 VCS 工具
- **SVN**: 支持 `svn status` 和 `svn diff` 输出
- **Mercurial**: 支持 `hg status` 输出

**效果**: 点击变更文件路径（如 `src/main/java/MyClass.java`）直接打开对应文件，快速查看和编辑变更内容

### 测试框架支持

#### JUnit 测试输出
```java
// JUnit 5 堆栈跟踪
at com.example.MyTest.testMethod(MyTest.java:25)
at org.junit.jupiter.engine.execution.ExecutableInvoker.invoke(ExecutableInvoker.java:115)

// JUnit 4 堆栈跟踪  
at com.example.MyTest.testMethod(MyTest.java:42)
```

#### 其他测试框架
- **TestNG**: 支持 TestNG 堆栈跟踪格式
- **Spock**: 支持 Groovy 测试框架输出
- **Jest**: 支持 JavaScript 测试输出

**效果**: 点击堆栈跟踪中的文件和行号（如 `MyTest.java:25`）直接跳转到测试失败位置，快速定位断言错误

以 `at ` 开头的 Java/Kotlin 栈帧由 IntelliJ 平台自带的链接处理，本插件会跳过这些行。

### 现代语言支持

#### Rust 开发
```rust
// Rust 编译器输出
error[E0308]: mismatched types
  --> src/main.rs:42:5
   |
42 |     "hello"
   |     ^^^^^^^ expected `i32`, found `&str`

// Cargo 测试输出
thread 'main' panicked at 'assertion failed', src/lib.rs:15:9
```

#### Go 语言
```go
// Go 编译器输出
./main.go:15:2: undefined: fmt.Printl
./main.go:20:5: syntax error: unexpected newline
```

**效果**: 点击编译器输出中的文件路径和位置（如 `src/main.rs:42:5`、`./main.go:15:2`）直接跳转到错误代码行，支持现代语言的编译器和测试输出格式

### Web 开发场景

#### Node.js 应用
```javascript
// Node.js 错误堆栈
Error: Something went wrong
    at Object.<anonymous> (/project/src/app.js:42:15)
    at Module._compile (module.js:456:26)
```

#### 前端构建工具
```bash
# Webpack 输出
ERROR in ./src/components/MyComponent.vue:25:3

# Vite 输出  
[vite] Internal server error: /src/main.ts:10:5
```

**效果**: 点击错误堆栈或构建输出中的路径（如 `/project/src/app.js:42:15`、`/src/main.ts:10:5`）直接跳转到前端源码对应位置，加速调试

### 移动开发

#### Android 开发
```java
// Android Studio 输出
E/AndroidRuntime: FATAL EXCEPTION: main
    at com.example.MainActivity.onCreate(MainActivity.java:25)
```

#### iOS 开发 (Swift)
```swift
// Xcode 输出
/Users/dev/Project/ViewController.swift:42:15: error: use of unresolved identifier
```

**效果**: 点击移动端日志或编译输出中的文件路径（如 `MainActivity.java:25`、`ViewController.swift:42:15`）直接跳转到源码对应行，快速定位崩溃和编译错误（`at ` 开头的 Java 栈帧由 IntelliJ 平台处理）

---

## 路径解析规则

插件按控制台里打出来的字面路径找文件：找到就成链，找不到就不成链。除 `.../` 截断路径外，不会按文件名或路径后缀在整个项目里搜索。

| 输出形态 | 对齐到哪里 |
|----------|------------|
| 绝对路径 | 存在就打开该文件；在项目内但不存在的不成链；在项目外且不存在的 Unix 绝对路径（如 Vite 的 `/src/main.ts`），去掉开头的 `/` 后按相对路径处理 |
| 带目录的相对路径（如 `src/index.ts`） | 先看项目根下是否存在；不存在再对齐 content root、source root、包根（含 `package.json` 的目录，`node_modules` 内除外；需开启 **Resolve paths relative to package.json modules**），必须完全一致；多个根下都有时弹出选择列表 |
| `../` 开头的相对路径（如 `../widgets/src/index.ts`） | 先看相对项目根是否存在；不存在且开启 **Resolve paths relative to package.json modules** 时，从每个包根出发解析，只认解析后与已索引文件完全一致的目标，不按后缀匹配；兄弟包落到同一文件时直接成链，落到多个文件时弹出选择列表 |
| 纯文件名（如 `package.json`、`./package.json`） | 只对应项目根下的文件 |
| 完全限定类名（如 `com.example.MyClass:42`） | source root 下的包路径，需开启 **Match Java-like Classes** |
| Git `--stat` 截断路径（如 `.../hooks/useChat.ts`） | 按路径段后缀匹配，多个命中弹出选择列表。缓存未命中时在预算内查找磁盘，跳过 IDE 排除目录；无法确认搜索范围或查找不完整时不成链 |

支持多种行列号后缀格式：`:10:5`、`:[10,5]`、`(10,5)`、`(line 10, column 5)`、`: line 10 column 5`、`, on line 10`、`'file' line 10`、`file.sh line 10`，以及 GitHub / Markdown 锚点式 `#L10`、`#L10C5`、`#L10-L20`（含 `file:///path#L10C5`）。URL 与路径周围的外层括号会自动按配平规则剥离，保留链接内部的配平括号（如 Wikipedia 词条），并剥离 URL 句末标点（`.`、`,`、`;` 以及非查询/锚点的末尾 `?`）。

普通日志中的 `.../` 截断路径使用相同规则。显式配置为项目内容根的目录符号链接可以参与查找，遍历时不会沿子目录符号链接跳出搜索范围。磁盘查找只对相同的完整后缀短暂复用结果（约 1 秒），不同后缀各自在预算内查找，避免漏掉外部新增目录里的同名文件。已有控制台行是否重新过滤取决于 IDE。

带目录的完整相对路径除缓存外，也会在已知 content/source roots 上直接检查磁盘文件，使外部新文件尚未进入 VFS 时仍能成链；多个根都存在同一路径时提供选择。该检查不递归扫描，尊重 excluded roots，不通过目录 symlink 查找根外文件。项目根的精确目标优先，纯文件名仍只对应项目根。包根只重验缓存里已有的候选，不逐个包检查磁盘，因此包内刚新建、尚未进入 VFS 的文件要等索引追上。

因此，工具在子目录（如 monorepo 的子包）里运行时：输出带目录的相对路径，该子目录含 `package.json`（如 tsc、eslint、vitest 在包内运行，且开启了上述设置），或是 content root / source root 时成链；指向其它包的 `../` 路径只在该子目录含 `package.json` 时成链；其它子目录不成链。输出纯文件名（包括 `./main.go` 这种写法），始终只对应项目根。


