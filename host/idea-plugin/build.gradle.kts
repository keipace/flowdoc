// IntelliJ IDEA 插件宿主模块
// 依赖 :app/:core/:lang-java/:llm-* 等已有模块，作为 IDE 宿主层扩展入口。
// 使用 gradle-intellij-plugin v1（org.jetbrains.intellij），目标 IDEA 2023.3+（JBR 17）。
//
// 根 build.gradle.kts 的 subprojects {} 块已注入：
//   - org.jetbrains.kotlin.jvm 插件
//   - group / version / repositories / jvmToolchain(21) / jvmTarget=17 / test 平台
// 本文件只声明插件专属配置，不重复上述设置。

plugins {
    id("org.jetbrains.intellij") version "1.17.4"
}

intellij {
    // Use locally installed IDEA instead of downloading ~500MB SDK (avoids GFW timeout)
    // Local: IntelliJ IDEA Ultimate 2023.3.5, build IU-233.14808.21, JBR 17
    localPath.set("D:/IDEA2023")
    // type auto-detected from local installation (IU)
    plugins.set(listOf("com.intellij.java"))
}

dependencies {
    implementation(project(":app"))
    implementation(project(":core"))
    implementation(project(":lang-java"))
    implementation(project(":lang-api"))
    implementation(project(":llm-api"))
    implementation(project(":llm-openai"))
    implementation(project(":llm-claude"))
    // Kotlin stdlib is bundled by the IntelliJ platform; do not declare it here
}

tasks {
    patchPluginXml {
        sinceBuild.set("233")   // IDEA 2023.3 (local installation)
        untilBuild.set("251.*") // IDEA 2025.1.x
    }

    buildSearchableOptions {
        enabled = false
    }
}
