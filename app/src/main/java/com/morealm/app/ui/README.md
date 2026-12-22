# ui/ — 纯 UI 层

所有 Composable 函数。只从 presentation 读状态，不包含业务逻辑。

- `reader/`     — 阅读器页面 + 设置面板 + TTS 面板
  - `renderer/` — 渲染器（Canvas / WebView / NativeText）
- `shelf/`      — 书架页面 + 书籍卡片 + 文件夹卡片
- `search/`     — 搜索页面
- `settings/`   — 设置页面（阅读设置/日志查看/替换规则）
- `profile/`    — 个人页（统计/主题编辑/WebDAV/关于）
- `source/`     — 书源管理页面
- `theme/`      — 主题定义（MoRealmTheme + 内置主题）
- `navigation/` — 导航（MainActivity + AppNavHost + BottomTab）
- `component/`  — 可复用 UI 组件
- `listen/`     — 听书页面（开发中）

职责边界：
- ✅ 从 ViewModel 读 StateFlow
- ✅ 调 ViewModel 方法响应交互
- ❌ 不直接调 domain 层
- ❌ 不包含业务逻辑

## 我的与设置层级

- `profile/ProfileScreen.kt` 保留首页阅读统计卡及其明细、年度报告交互；统计不迁入父级菜单。
- `profile/ProfileSettingsScreen.kt` 维护六个父级入口。菜单组使用透明底、12dp 圆角细线框，标题与边框独立留白；不要恢复为每行一张实心卡片。
- 主题选择、跟随系统及主题导入导出位于「外观与主题 → 主题与配色」。`ThemeSettingsScreen` 和主题编辑器共用导航壳传入的活动级 `ThemeViewModel`，保持主题同步与消息流的作用域不变。
- 导出、导入、WebDAV 与迁移统一位于「备份与恢复」；沿用现有独立业务页面和状态，不合并恢复流程。
- 父级菜单由 `ProfileSettingsFeature` 注册为真实导航目的地；首页入口继续经过激活 Tab 守护，返回操作使用现有导航栈。
