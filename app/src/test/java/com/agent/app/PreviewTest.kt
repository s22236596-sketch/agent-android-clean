package com.agent.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

class PreviewTest {
    @Test
    fun servesWorkspaceAndBlocksOutsidePaths() {
        val parent = Files.createTempDirectory("preview").toFile()
        val root = File(parent, "site").apply { mkdirs() }
        File(root, "index.html").writeText("<h1>ok</h1>")
        File(parent, "secret.txt").writeText("no")
        val url = Preview.start(root)
        assertEquals("<h1>ok</h1>", URL(url).readText())
        val outside = URL(url + "%2e%2e/secret.txt").openConnection() as HttpURLConnection
        assertEquals(404, outside.responseCode)
        parent.deleteRecursively()
    }
}
