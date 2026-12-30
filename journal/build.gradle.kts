plugins {
    `java-library`
}

group = "dev.crosscurrent"

repositories {
    mavenCentral()
}

// Only the tests use an outside library.
dependencies {
    api(project(":protocol"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile> {
    options.release = 25
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
}

tasks.test {
    // The slow tests wait more than they work, so they can run side by side.
    maxParallelForks = 3
}
