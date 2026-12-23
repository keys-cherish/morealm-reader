# 构建 MoRealm

## 环境

- JDK 17、Android SDK 35、NDK 27.0.12077973、CMake 3.22.1。
- 使用主仓自带 Gradle wrapper，不用系统 Gradle。
- Python 3.10+ 和 Git 用于一次性获取独立 EPUB 依赖。

## 获取 EPUB 依赖

`epub-lib` 保持独立维护。请先向维护者申请访问权限，将仓库地址设置为环境变量 `EPUB_LIB_REPOSITORY`。
构建账号需要主仓和依赖仓库的读取权限。
主仓的 `gradle/epub-lib.version` 固定兼容提交，CI 与本地获取脚本使用同一个版本。

```bash
git clone --branch dev https://github.com/keys-cherish/morealm-reader.git
cd morealm-reader
python scripts/bootstrap_epub.py --repository "$EPUB_LIB_REPOSITORY"
```

脚本默认写入相邻的 `../epub-lib`，使用本机 Git 凭据助手或 SSH 身份。
也可通过环境变量 `EPUB_LIB_REPOSITORY` 指定地址，不要在主仓提交访问令牌或私钥。
已有工作区含改动时保留改动，不做 reset、clean 或强制切换。

自定义位置：

```bash
python scripts/bootstrap_epub.py --repository "$EPUB_LIB_REPOSITORY" --directory /path/to/epub-lib
./gradlew -PepubLibDir=/path/to/epub-lib :app:assembleDebug
```

Windows 使用 `gradlew.bat`。也可设置 `EPUB_LIB_DIR` 环境变量。
解析顺序为显式参数/环境变量，然后 `../epub-lib`、已有的 `temp/epub-lib`。
显式配置无效时直接报错，不静默选用另一份旧库。

没有库访问权限时，可安装正式 APK；主仓的 clone 本身不包含这项独立依赖。
这不是 Android SDK、Gradle 缓存或 Maven 镜像问题，反复清缓存不会补出库源码。

## 构建与检查

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Debug 输出为 `app/build/outputs/apk/debug/app-debug.apk`。
安装后可按更新说明[自动生成实际页面效果图](../scripts/release-story.md)，或先运行 `python3 scripts/release_story.py --plan` 预览场景。
Release 签名按 [release-setup.md](release-setup.md) 配置。

GitHub Actions 继续使用 `SIBLING_DEPLOY_KEY` 和 `SIBLING_GIT_URL` 两项 secrets；
`SIBLING_GIT_URL` 设置为依赖仓库的 SSH 地址，部署密钥需有该库的读取权限。
获取步骤调用相同脚本并检出固定提交，不再跟随独立仓库默认分支的最新 HEAD。
