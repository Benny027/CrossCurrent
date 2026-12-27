// "./gradlew jars" makes jars/crosscurrent.jar, the one file that people download. The worker plugin and the GUI are
// inside, and it puts them where they belong.
val jars by tasks.registering(Jar::class) {
    archiveFileName = "crosscurrent.jar"
    destinationDirectory = file("jars")
    manifest { attributes("Main-Class" to "dev.crosscurrent.program.Start") }
    val program = project(":program").tasks.named<Jar>("jar")
    dependsOn(program, gradle.includedBuild("gui").task(":jar"))
    from(program.map { zipTree(it.archiveFile) }) { exclude("META-INF/MANIFEST.MF") }
    into("machines") {
        from(gradle.includedBuild("gui").projectDir.resolve("build/libs/crosscurrent-gui.jar"))
        findProject(":platforms:paper")?.let { from(it.tasks.named("jar")) }
    }
    if (findProject(":platforms:paper") == null) {
        doLast { logger.warn("The worker plugin isn't in it, because it's built with Paper's own files. See platforms/paper/README.md") }
    }
}
