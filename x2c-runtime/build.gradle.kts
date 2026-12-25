plugins {
    `java-library`
    `maven-publish`
}

val androidSdkDirectory = System.getenv("ANDROID_HOME")
    ?: System.getenv("ANDROID_SDK_ROOT")
    ?: "${System.getProperty("user.home")}/Library/Android/sdk"
val androidJar = file("$androidSdkDirectory/platforms/android-36/android.jar")

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(17))
    withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(8)
}

dependencies {
    // X2cRouter shares the route syntax; dual-mode modules also need the component annotations.
    api(project(":x2c-plugin-api"))
    compileOnly(files(androidJar))
    testImplementation("junit:junit:4.13.2")
}

// Minimal Android doubles live outside every published source set. Exercise registration and
// callback identity without executing the throwing methods in the compile-only android.jar.
val compileLifecycleTest by tasks.registering(JavaCompile::class) {
    dependsOn(tasks.classes)
    source(layout.projectDirectory.dir("src/lifecycleTest/java"))
    // Test compile classpath = main output + JUnit, deliberately without android.jar.
    classpath = sourceSets.test.get().compileClasspath
    destinationDirectory.set(layout.buildDirectory.dir("lifecycle-test/classes"))
}

tasks.test {
    useJUnit()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

val lifecycleTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Runs lifecycle and image tests against unpublished Android doubles."
    dependsOn(compileLifecycleTest)
    testClassesDirs = files(compileLifecycleTest.flatMap { it.destinationDirectory })
    classpath = files(compileLifecycleTest.flatMap { it.destinationDirectory }) +
        sourceSets.test.get().runtimeClasspath
    useJUnit()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

tasks.check {
    dependsOn(lifecycleTest)
}

publishing {
    publications {
        create<MavenPublication>("runtime") {
            from(components["java"])
            artifactId = "x2c-runtime"
        }
    }
}
