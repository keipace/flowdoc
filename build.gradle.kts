// 此文件是根项目的公共构建配置文件。
// 作用：在 plugins 块中统一锁定所有插件版本，在 subprojects 块中向所有子模块注入共享配置，
//       避免各子模块重复声明 group、version、仓库、JVM 版本和测试平台等相同内容。

// apply false：仅从 libs.versions.toml 锁定插件版本，不在根项目本身应用。
// 子模块若需序列化功能，须在各自的 build.gradle.kts 中单独执行 apply/alias。
plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// 以下配置会被注入到所有子模块（:core、:app、:lang-*、:llm-*、:host-* 等）。
subprojects {
    // subprojects {} 不属于 plugins {} DSL，无法使用 alias()，只能用字符串形式 apply。
    // 版本由根 plugins 块中的 alias(... apply false) 统一锁定，此处只负责应用。
    apply(plugin = "org.jetbrains.kotlin.jvm")

    group = "cn.flowdoc"
    version = "0.1.0"

    // Gradle daemon 以 UTF-8 写 argfile，但 Windows native JVM launcher 以 GBK 读取，
    // 导致路径中的中文字符损坏，class 无法加载。将构建输出重定向到纯 ASCII 路径规避此问题。
    layout.buildDirectory.set(file("C:/tmp/flowdoc-build/${project.path.removePrefix(":").replace(":", "-")}"))

    repositories {
        mavenCentral()
    }

    // 通过 toolchain 声明 JVM 版本，Gradle 会自动下载或定位本机 JDK 21，无需手动设置 JAVA_HOME。
    extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
        jvmToolchain(21)
    }

    // 输出字节码目标为 JVM 17，使插件模块的依赖 JAR 能在 IDEA 2023.3（JBR 17）上加载。
    // jvmToolchain(21) 仍使用 JDK 21 编译器；JDK 21 / JVM 21 均可向下运行 JVM 17 字节码。
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
        kotlinOptions.jvmTarget = "17"
    }
    tasks.withType<JavaCompile> {
        sourceCompatibility = "17"
        targetCompatibility = "17"
    }

    tasks.withType<Test> {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
        }
    }
}
