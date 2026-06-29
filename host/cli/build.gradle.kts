plugins {
    application
}

application {
    mainClass.set("flowdoc.cli.MainKt")
    applicationName = "flowdoc"
}

dependencies {
    implementation(libs.kotlin.stdlib)
    implementation(libs.clikt)
    implementation(libs.slf4j.api)
    implementation(project(":app"))
    implementation(project(":core"))
    implementation(project(":lang-java"))
    implementation(project(":lang-api"))
    implementation(project(":llm-api"))
    implementation(project(":llm-openai"))
    runtimeOnly(libs.logback.classic)
}

tasks.jar {
    manifest {
        attributes["Main-Class"] = "flowdoc.cli.MainKt"
    }
    // 打包所有依赖（fat jar）
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
