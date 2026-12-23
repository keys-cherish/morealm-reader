# 更新效果图（出片模式）

这个工具从更新说明选择场景，在指定的 **Android 调试包** 里实际打开页面，保存截图并排成 4:5 图片。它不模拟应用 UI、不读取个人书库作为素材，也不上传或发布。它不是 GIF、视频或自动对比历史版本的工具。

依赖：Python 3.10+、Pillow 10+、ADB、已解锁的专用 Android 测试设备。建议单独的 `readerSlot`：脚本会停止指定的调试包、设置阅读模式、导入原创样书，不会清除已有数据。先手工完成首次启动的系统权限及沉浸式提示，关闭通知和悬浮窗。不要对日常使用的调试包出片。

```bash
# 不接设备也可先确认计划。省略 --notes 时读取仓库 update.json 的 body。
python3 scripts/release_story.py --plan --notes changes.txt

# 一条命令：构建、安装指定调试包，然后按更新说明自动出片。
python3 scripts/dev.py install --serial emulator-5554 --slot releaseqa \
  --story-out temp/stories --notes changes.txt

# 已安装时直接出片。--font 可省略，自动查找本机常用中文字体或拉取设备系统字体。
python3 scripts/release_story.py --serial emulator-5554 --slot releaseqa \
  --out temp/stories --notes changes.txt --font /path/to/CJK.otf
```

示例 `changes.txt`：`修复图文绕排、人物表格、插图、诗节换行、注音和脚注。` 每个关键词组只选一次，按首次出现的次序输出。脚注场景会在样书中定位真实注号并点开，只有能从 UI 确认弹窗文字时才生成图片。还有章节目录、书架设置、书源设置、备份、外观及阅读设置。没有匹配的正文场景时用普通正文补一张。关键词只做场景路由；图片不证明实际修复或功能全覆盖。

`--night` 选择夜间设置页和深色卡片背景，不强制改变阅读器的正文主题。`--detail 0.1 0.1 0.8 0.3` 另存指定局部的引导图，坐标依次为归一化左、上、宽、高。`--raw-only` 跳过排版，不需要中文字体。

每次产生独立的 `story-xxxxxxxx/`：

- `overview.jpg`：本次全部效果图的联系表，方便审核；
- `NN-场景-card.jpg`：1200×1500 的单张更新效果图；`NN-场景.jpg` 为未加标注的页面截图；
- `story.json`：场景、标题、图注、原图和卡片的对应关系；`sequence.json` 保留原有截图、局部图顺序。

前台不符、重复画面、近似空白、样书导入或排版未确认时退出非零，不导出半套图片。设备必须允许 `adb logcat`，脚注还需要 `uiautomator dump`。先检查 `--slot` 与设备，再看本次启动的 `ReaderLab`、`ExtOpen`、`PageLevelCore` 日志。不要跳过验证来获取截图。

脚本自测：`python3 scripts/test_release_story.py`。真实设备复测应额外打开 `overview.jpg` 核对场景内容、通知、字体与遮挡。
