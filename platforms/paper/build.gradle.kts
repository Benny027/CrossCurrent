plugins {
    `java-library`
}

group = "dev.crosscurrent"

repositories {
    mavenCentral()
}

// Paper unpacks itself into these folders the first time it starts, so nothing has to be downloaded for this.
val paper = rootProject.file("experiments/cluster-test/run/paper")

dependencies {
    implementation(project(":protocol"))
    compileOnly(fileTree(paper.resolve("versions")) { include("**/paper-*.jar") })
    compileOnly(fileTree(paper.resolve("libraries")) { include("**/*.jar") })
}

tasks.withType<JavaCompile> {
    options.release = 21
    options.encoding = "UTF-8"
}

// One file with everything in it that Paper doesn't have.
tasks.jar {
    archiveFileName = "crosscurrent-worker.jar"
    dependsOn(configurations.runtimeClasspath) // They have to be built first.
    from(configurations.runtimeClasspath.get().map { zipTree(it) })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
