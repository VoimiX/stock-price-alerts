package tickerping

import java.nio.file.Files
import kotlin.test.*
import tickerping.admin.readActivity

class HttpsActivityTest {
    @Test fun rotatedFilesAndTimeWindow() {
        val dir = Files.createTempDirectory("tp-https")
        try {
            assertEquals(false, readActivity(dir, 100000)["available"])
            Files.writeString(dir.resolve("started"), "1000")
            Files.writeString(dir.resolve("access.log.1"),
                "13600.100 192.0.2.1 NL 404 vcs\n13601.020 192.0.2.2 NL 404 env\n")
            Files.writeString(dir.resolve("access.log"),
                "99000.500 192.0.2.2 NL 401 admin\n99999.100 ::1 - 429 other GET /demo/test?hidden=1\n100000.000 ::1 - 503 admin\nbad")
            val result = readActivity(dir, 100000)
            assertEquals(4, result["total"])
            assertEquals(2, result["flagged"])
            assertEquals(1, result["errors"])
            assertEquals(2, result["unique"])
            assertEquals(13600L, result["since"])
            val recent = result["recent"] as List<*>
            assertEquals("GET /demo/test", (recent[0] as Map<*, *>)["request"])
            assertEquals("", (recent[1] as Map<*, *>)["request"])
            assertEquals(24, (result["hours"] as List<*>).size)
            for (n in 2..4) Files.createFile(dir.resolve("access.log.$n"))
            assertEquals(false, readActivity(dir, 101000)["rotated"])
            Files.writeString(dir.resolve("access.log.1"), "98001.020 192.0.2.2 NL 404 env\n")
            assertEquals(true, readActivity(dir, 101000)["rotated"])
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
