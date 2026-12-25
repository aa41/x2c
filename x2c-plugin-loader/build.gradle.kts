plugins {
    `java-library`
    `maven-publish`
}

val androidSdkDirectory = System.getenv("ANDROID_HOME")
    ?: System.getenv("ANDROID_SDK_ROOT")
    ?: "${System.getProperty("user.home")}/Library/Android/sdk"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(17))
    withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(8)
}

dependencies {
    api(project(":x2c-runtime"))
    implementation(project(":x2c-plugin-api"))
    compileOnly(files("$androidSdkDirectory/platforms/android-36/android.jar"))
    testImplementation("junit:junit:4.13.2")
    // android.jar only provides stubs of org.json.
    testImplementation("org.json:json:20180813")
}

tasks.test {
    useJUnit()
    testLogging { events("failed"); showStandardStreams = false }
}

publishing {
    publications {
        create<MavenPublication>("pluginLoader") {
            from(components["java"])
            artifactId = "x2c-plugin-loader"
        }
    }
}
