dependencies {
    implementation(libs.kotlin.stdlib)
    implementation(project(":lang-api"))
    implementation(project(":core"))
    implementation(libs.javaparser.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.junit.jupiter.params)
    testRuntimeOnly(libs.logback.classic)
}
