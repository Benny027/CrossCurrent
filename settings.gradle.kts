rootProject.name = "crosscurrent"

// The server software. The GUI in gui/ is still its own build.
include("core", "protocol", "journal", "master", "gateway")

// The worker is built against a Paper server that has started once. Without one, everything else still builds.
if (file("experiments/cluster-test/run/paper/versions").isDirectory) include("platforms:paper")
