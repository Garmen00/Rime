// Companion plugin. Talks to the fork only through dev.ducky.rime.api.
dependencies {
    compileOnly(project(":rime-api"))
}

tasks.jar {
    archiveBaseName = "RimeControl"
    archiveVersion = "1.5"
}
