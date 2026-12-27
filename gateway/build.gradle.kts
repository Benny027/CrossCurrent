plugins {
    `java-library`
}

group = "dev.crosscurrent"

repositories {
    mavenCentral()
}

// Only the tests use an outside library.
dependencies {
    implementation(project(":protocol"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile> {
    options.release = 21
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
}
