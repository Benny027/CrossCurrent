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

// How the GUI gets its data is the GUI's own code, so both always agree.
sourceSets.main {
    java {
        srcDir("../gui/src/main/java")
        include("dev/crosscurrent/master/**", "dev/crosscurrent/link/*")
        exclude("**/Startup.java", "**/ClusterSource.java")
    }
}

tasks.withType<JavaCompile> {
    options.release = 25
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
}
