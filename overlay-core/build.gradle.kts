plugins {
    id("org.jetbrains.kotlin.jvm")
}

dependencies {
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

tasks.register<JavaExec>("preview") {
    group = "verification"
    description = "Render preview PNGs and report.json from material.json fixtures."
    mainClass.set("li.joye.manyu.overlay.preview.PreviewMainKt")
    classpath = sourceSets["main"].runtimeClasspath
    val inputs = System.getenv("PREVIEW_INPUTS").orEmpty()
    val out = System.getenv("PREVIEW_OUT") ?: layout.projectDirectory.dir("preview").asFile.path
    val font = System.getenv("PREVIEW_FONT").orEmpty()
    args("--inputs", inputs, "--out", out, "--font", font)
}
