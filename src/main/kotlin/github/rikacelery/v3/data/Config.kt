package github.rikacelery.v3.data

import java.io.File

data class SystemConfig(
    val outputDir: File,
    val tmpDir: File,
    val port: Int,
    val tls: Boolean = true,
    val configPath: String = "rooms.json",
    val apiToken: String = ""
)
