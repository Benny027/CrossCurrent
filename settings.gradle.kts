rootProject.name = "crosscurrent"

include("core", "protocol", "journal", "master", "gateway", "map", "program")

// The GUI can also be built on its own.
includeBuild("gui")

// The worker is built against a Paper server that has started once. Without one, everything else still builds.
if (file("experiments/cluster-test/run/26.3/paper/versions").isDirectory) include("platforms:paper")
