# AI 协作说明

本文件适用于整个仓库。与贡献者沟通、提交说明和 PR 描述优先使用中文。

## 开始工作

1. 先读 CONTRIBUTING.md、README.md、docs/开发备注.md 和相关代码。
2. 检查 git status，保留已有改动；不重置、不覆盖其他人的工作。
3. 从上游最新 main 创建独立功能分支。一项问题一个 PR，避免无关重构。
4. 用户明确指令优先；遇到范围不清的问题先说明，不能擅自扩大功能。
5. 新功能和较大修改先查看 Issue、确认任务认领和验收标准；已在任务中确认的范围无需重复询问。小型修复可直接准备 PR。
6. 同步 Fork 后仍需更新当前功能分支；冲突必须结合双方意图解决，不擅自强推共享分支。已有独立版本应分项贡献，保留作者和来源。

## 实现约束

- Kotlin、Gradle Kotlin DSL、传统 Xposed API 82；保持 LSPosed/LSPatch 兼容。
- hook 安装及回调需要异常保护，失败记录日志并降级，避免输入法崩溃。
- 方法定位优先类名、方法名、参数类型；降级定位需要说明和日志。
- 遵守模块总开关和现有读屏检测；兼顾触摸浏览开关、抬手/标准输入、快速输入及豆包原生空格/删除配置。
- 不自行改变更新地址、签名、包名、版本号和发布配置。变更这些内容须有维护者明确要求。
- 不复制讯飞、天坦等专有代码或资源。外部代码、数据必须核对许可，记录来源并保留署名。
- 不提交用户日志、输入内容、账号、密钥、本机配置、第三方 APK、docs/local/ 归档资料。
- docs/使用说明.txt 和 package/使用说明.txt 应保持一致，更新时保留 UTF-8 BOM。
- 适配新豆包版本须同步更新 ConfigSpec.SUPPORTED_VERSIONS、README.md、docs/使用说明.txt 和 package/使用说明.txt。
- 豆包语音长按区域不可硬编码静态文案：asr_long_press_text 仅表示中间区文案，左右区状态须结合 asr_action_btn 布尔字段（1.5.4–1.5.6 为 r/s，1.5.7+ 为 s/t）并动态读取文案以兼容“说完即发”模式；取消区须兼容“撤回/取消”字样以确保调用 Voice.discard()。
- 有候选词时豆包会动态改写右下角动作键名称（如“搜索”→“确定”或各 App 自定义标签），排除回车/动作键须采用“底行最右下角几何位置 + 名称集合”双重判定，不能仅靠静态名称枚举。
- 解释词库须支持完整 Unicode 汉字码点（基本区、扩展 A–I 区代理对、兼容汉字与“〇”），使用单字 String 作为键，避免 16 位 Char 截断。
- 首页状态栏检测到模块不匹配时，告警文字须置顶在“当前版本”之前；集成模式（LOCAL_INTEGRATED）与本地/Root 模式须严格分流（前者只引导“一键注入新模块”，后者只引导“去强行停止豆包输入法”）。
- 检查更新保持纯直连 GitHub（优先 Releases API，失败回退 GitHub Raw），不回退第三方 CDN 缓存，避免旧缓存误报“已是最新版本”。
- Android 应用私有目录原子写文件严禁使用 `Files.createLink()`（SELinux 会拦截普通应用的 `link(2)` 系统调用导致首次写入报错），须采用临时文件 + `fd.sync()` + 校验后同目录 `renameTo`（兜底不覆盖 `Files.move`）。
- 在普通后台线程（无 `Looper`）禁止直接调用 `Context.getSystemService(CLIPBOARD_SERVICE)` / `setPrimaryClip`；日志复制等后台任务写剪贴板必须切回主线程，且 `goAsync()` 广播异常时须回传错误文案，避免静默无响应。
- 单字光标移动、按键回声、布局回调和 `ACTION_MOVE` 等热路径避免无上限 `getExtractedText()` 全文拷贝（优先局部窗口，读取前须通过 `InputPrivacy.mayRead()` 密码框门控并校验 `setSelection()` 返回值），避免在 `OnGlobalLayoutListener` / `ACTION_MOVE` 中执行同步 Binder IPC 或未缓存的全树遍历/键表重建。

## 验证与交付

- 修改代码后执行适当编译检查：Windows 使用 .\gradlew.bat assembleRelease，Linux 使用 bash ./gradlew assembleRelease。
- 编译环境：JDK 17 或 21，Android SDK platform 35；不要把自己的 SDK 路径提交。
- 涉及触摸、焦点、语音、候选的修改，需要记录实际使用的手机、豆包版本、读屏和配置。不能把编译通过说成实机通过。
- 尚未实机验证时明确写出，不编造测试结果。参考 docs/兼容性测试清单.md。
- PR 描述写清触发条件、行为变化、测试结果和剩余限制。
- 提交或推送前确认贡献者已授权；只推送到贡献者自己的功能分支。不得擅自合并上游、移动标签、发布 Release 或强推上游 main。
- 提交前检查 git diff 和暂存区，只包含本次任务的文件。
- `ConfigSpec.MODULE_VERSION_CODE` / `MODULE_VERSION_NAME` 为 Kotlin `const val`（编译期内联），修改版本号或发布前必须执行全量编译（`clean assembleRelease`）而非增量编译，并校验产出的 APK DEX 中无旧版本号字符串残留。
