plugins {
    `java-library`
}

group = "dev.crosscurrent"

repositories {
    mavenCentral()
}

// Only the tests use an outside library.
dependencies {
    implementation(project(":journal"))
    implementation(project(":master"))
    implementation(project(":gateway"))
    implementation(project(":map"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// An old Java has to be able to read this one class, to say that it's too old.
val start by sourceSets.creating

tasks.withType<JavaCompile> {
    options.release = 25
    options.encoding = "UTF-8"
}

tasks.named<JavaCompile>(start.compileJavaTaskName) {
    options.release = 8
    options.compilerArgs.add("-Xlint:-options") // Java 25 warns that it's old. That's the point.
}

tasks.test {
    useJUnitPlatform()
}

// One file with everything in it.
tasks.jar {
    archiveFileName = "crosscurrent.jar"
    manifest { attributes("Main-Class" to "dev.crosscurrent.program.Start") }
    from(start.output)
    dependsOn(configurations.runtimeClasspath) // They have to be built first.
    from(configurations.runtimeClasspath.get().map { zipTree(it) })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
