// 此文件是 :core 模块的构建配置。
// :core 是整个项目的核心域模块，包含：领域模型(model)、注解解析器(parser)、
// 图表渲染器(render)、规则引擎(rules)、漂移检测(drift)、索引(index)、写回(writeback)。
// 其他所有模块均依赖此模块，因此此处只引入必要的最小依赖，避免传递不必要的依赖到下游。

dependencies {
    implementation(libs.kotlin.stdlib)
    // slf4j 只依赖 API，不绑定具体实现；运行时由宿主模块（host-cli 等）提供 logback 实现。
    implementation(libs.slf4j.api)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.junit.jupiter.params)
    testImplementation(libs.mockk)
    // logback 仅在测试运行时提供日志实现，不污染主代码的编译依赖。
    testRuntimeOnly(libs.logback.classic)
}
