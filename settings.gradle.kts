// 此文件是 Gradle 多模块项目的入口配置文件。
// 作用：声明根项目名称，注册所有参与构建的子模块，并将逻辑模块名映射到对应的物理目录。
// Gradle 启动时首先读取此文件，确定整个构建的模块边界；未在此注册的目录不会被构建系统感知。

// pluginManagement：配置插件解析仓库。
// 阿里云镜像代理了 Maven Central 和 Gradle Plugin Portal，规避中国大陆网络对 plugins.gradle.org 的访问限制。
// JetBrains cache-redirector 确保 IntelliJ SDK 相关插件在境内可达。
pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/public")
        maven("https://cache-redirector.jetbrains.com/plugins.gradle.org/m2")
        gradlePluginPortal()
    }
}

rootProject.name = "flowdoc"

// 注册所有参与构建的子模块。
// :core、:app 的物理目录与模块名一致（core/、app/），无需额外映射。
// :lang-*、:llm-*、:host-* 的物理目录采用嵌套结构，需在下方显式指定 projectDir。
// examples/ 目录仅存放示例源码，无 build.gradle.kts，不参与构建，故不在此注册。
include(
    ":core",
    ":lang-api",
    ":lang-java",
    ":llm-api",
    ":llm-openai",
    ":llm-claude",
    ":app",
    ":host-cli",
    ":host-idea-plugin"
)

// 将逻辑模块名映射到嵌套的物理目录。
// 采用 :lang-api 而非 :api 的命名方式，是为了避免不同分组下出现同名模块导致 Gradle 冲突。
project(":lang-api").projectDir    = file("lang/api")
project(":lang-java").projectDir   = file("lang/java")
project(":llm-api").projectDir     = file("llm/api")
project(":llm-openai").projectDir  = file("llm/openai")
project(":llm-claude").projectDir  = file("llm/claude")
project(":host-cli").projectDir         = file("host/cli")
project(":host-idea-plugin").projectDir = file("host/idea-plugin")
