plugins {
    `java-library`
}

// An ordinary JVM library packaged into a plugin payload as a private dependency.
java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}
