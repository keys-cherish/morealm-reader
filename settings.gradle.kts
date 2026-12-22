pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    @Suppress("UnstableApiUsage")
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "MoRealm"
include(":app")

// EPUB 依赖保持独立；显式路径优先，默认沿用相邻开发工作区。
val explicitEpubPath = providers.gradleProperty("epubLibDir")
    .orElse(providers.environmentVariable("EPUB_LIB_DIR")).orNull
val epubCandidates = explicitEpubPath?.let { listOf(file(it)) }
    ?: listOf(file("../epub-lib"), file("temp/epub-lib"))
val epubBuild = epubCandidates.firstOrNull { candidate ->
    candidate.resolve("settings.gradle.kts").isFile &&
        listOf("epub-core", "epub-compat", "epub-layout", "epub-render").all {
            candidate.resolve("$it/build.gradle.kts").isFile
        }
} ?: throw GradleException(
    "缺少 EPUB 独立构建。已检查：${epubCandidates.joinToString()}。" +
        "请按 docs/building.md 获取库访问权限并运行 python scripts/bootstrap_epub.py；" +
        "已有库可用 -PepubLibDir=路径 或 EPUB_LIB_DIR 指定。"
)
includeBuild(epubBuild)
