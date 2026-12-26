package tickerping

import java.nio.file.Files
import kotlin.test.*
import tickerping.admin.readActivity

class HttpsActivityTest {
    @Test fun blockedBeforePaginationKeepsGlobalStatsAndMatchesExactWebBans() {
        val dir = Files.createTempDirectory("tp-blocked")
        try {
            val now = java.time.Instant.now().epochSecond
            val blocks = tickerping.admin.BlockIndex((1..8).associate { "192.0.2.$it" to "manual" } +
                mapOf("192.0.2.9" to "router", "2001:db8::1" to "adminScan"))
            val lines = (1..9).map { "${now-50+it} 192.0.2.$it US 404 adminScan" }
            Files.write(dir.resolve("access.log.1"), lines)
            Files.write(dir.resolve("access.log"), listOf("$now 2001:db8:0::1 US 400 other",
                "$now 192.0.2.7 US 502 admin") + (1..10).map { "$now 192.0.3.$it US 400 other" })
            fun page(n: Int) = tickerping.admin.httpsActivity(n, false, blocks, dir)
            val first = page(1)
            assertEquals(20, first["flagged"])
            assertEquals(1, first["errors"])
            assertEquals(10, first["matching"])
            assertEquals(2, first["pages"])
            val bans = first["bans"] as Map<*, *>
            assertEquals(7, (bans["blocked"] as List<*>).size)
            assertEquals(listOf("adminScan", "router"), (bans["automaticReasons"] as Collection<*>).toList())
            assertEquals(3, (page(2)["recent"] as List<*>).size)
            val empty = tickerping.admin.httpsActivity(2, false, tickerping.admin.BlockIndex(emptyMap()), dir)
            assertEquals(1, empty["page"])
            assertEquals(0, empty["matching"])
            assertTrue((empty["recent"] as List<*>).isEmpty())
            assertEquals(3, tickerping.admin.httpsActivity(1, false, directory = dir)["pages"])
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun onlyBanVisibleUnprotectedAddresses() {
        val data = mapOf("recent" to listOf(mapOf("ip" to "a"), mapOf("ip" to "a"),
            mapOf("ip" to "b", "operator" to true), mapOf("ip" to "c"),
            mapOf("ip" to "d", "status" to 429, "path" to "/admin/flags/de.svg")))
        for (ip in listOf("b", "c", "d", "outside")) {
            assertNull(tickerping.admin.webBans(data, "c", listOf(ip)) { fail("unexpected call") })
        }
        val updated = tickerping.admin.webBans(data, "c", listOf("a")) {
            assertEquals(listOf("a", "b", "c", "d"), it["ips"])
            mapOf("blocked" to listOf("a"), "eligible" to emptyList())
        }
        assertNotNull(updated?.get("bans"))
        assertNull(tickerping.admin.webBans(data, "c", listOf("a")) { mapOf("blocked" to emptyList()) })
    }

    @Test fun countOnlyAdminChallengesAcrossRotationAndPages() {
        val dir = Files.createTempDirectory("tp-challenges")
        try {
            val challenge = "::1 FI 401 admin"
            Files.writeString(dir.resolve("access.log.1"), "13600 $challenge\n13601 $challenge")
            val file = dir.resolve("access.log")
            Files.writeString(file, "99997 ::1 FI 401 other\n99998 $challenge v2 0.001 - - - GET /admin - Browser\n100000 $challenge\n100001 $challenge")
            assertEquals(2, readActivity(dir, 100000)["authChallenges"])
            assertEquals(2, readActivity(dir, 100000, 1)["authChallenges"])
            assertEquals(0, readActivity(dir, 200000)["authChallenges"])
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun adminScannerIncludesLegacyHttpAndNewHttpsOnlyForTheTargetPath() {
        val dir = Files.createTempDirectory("tp-admin-scan")
        try {
            val path = "/static/admin/javascript/hetong.js"
            Files.writeString(dir.resolve("access.log"), listOf(
                "other v2http 0.000 - - - GET $path - Browser",
                "adminScan v2 0.000 - - - GET $path - Browser",
                "other v2http 0.000 - - - GET $path.map - Browser",
                "other v2http 0.000 - - - GET / - $path"
            ).joinToString("\n") { "99999.100 ::1 FI 404 $it" })
            val rows = readActivity(dir, 100000)["recent"] as List<*>
            assertEquals(listOf("http", "http", "adminScan", "adminScan"), rows.map { (it as Map<*, *>)["kind"] })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun port80SharesHistoryWithHttpsAndSeparatesErrors() {
        val dir = Files.createTempDirectory("tp-http")
        try {
            val prefix = "99999.100 ::1 FI "
            val detail = "v2http 0.001 - - - GET /demo page,,,,,,, Demo Browser"
            Files.writeString(dir.resolve("access.log.1"), prefix + "404 router " + detail.replace("/demo", "/boaform/login.asp"))
            Files.writeString(dir.resolve("access.log"), listOf("404 other", "404 other $detail",
                "404 env v2 0.001 - - - GET /.env - Browser", "502 other $detail").joinToString("\n") { prefix + it })
            val data = readActivity(dir, 100000)
            val rows = (data["recent"] as List<*>).map { it as Map<*, *> }
            assertEquals(5, data["total"])
            assertEquals(3, data["flagged"])
            assertEquals(listOf("env", "http", "router"), rows.map { it["kind"] })
            assertEquals(listOf("HTTPS", "HTTP", "HTTP"), rows.map { it["protocol"] })
            assertEquals("Demo Browser", rows[1]["userAgent"])
            assertEquals(listOf("page"), rows[1]["parameters"])
            assertEquals("HTTP", ((data["serverRecent"] as List<*>).single() as Map<*, *>)["protocol"])
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun badRequestsIncludeLegacyRowsAndRedactedDetails() {
        val dir = Files.createTempDirectory("tp-bad-request")
        try {
            Files.writeString(dir.resolve("access.log"), listOf(
                "99996.100 ::1 GB 400 other",
                "99997.100 ::1 - 401 admin",
                "99998.100 ::1 - 400 other  - - -",
                "99999.100 ::1 FI 400 wordpress GET /demo token,page,,,,,, Demo Browser 2"
            ).joinToString("\n"))
            val result = readActivity(dir, 100000)
            val rows = (result["recent"] as List<*>).map { it as Map<*, *> }
            assertEquals(3, result["flagged"])
            assertTrue(rows.all { it["kind"] == "badRequest" })
            assertEquals("GET /demo", rows.first()["request"])
            assertEquals(listOf("token", "page"), rows.first()["parameters"])
            assertEquals("Demo Browser 2", rows.first()["userAgent"])
            assertEquals("", rows[1]["request"])
            assertEquals(false, rows.last()["parametersKnown"])
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun detailsSeparateServerErrorsAndSkipInitialChallenge() {
        val dir = Files.createTempDirectory("tp-details")
        try {
            val prefix = "99999.100 ::1 FI "
            val line = "admin v2 0.023 6 page=2 invalid_query GET /admin - Demo Browser"
            Files.writeString(dir.resolve("access.log"), listOf("401 admin", "401 $line", "403 $line",
                "400 $line", "500 admin", "503 " + line.replace("page=2", "password=secret"))
                .joinToString("\n") { prefix + it })
            val data = readActivity(dir, 100000)
            val rows = (data["recent"] as List<*>).map { it as Map<*, *> }
            assertEquals(listOf("badRequest", "forbidden", "auth"), rows.map { it["kind"] })
            assertEquals(1, data["authChallenges"])
            assertEquals(23L, rows.first()["durationMs"])
            assertEquals(6L, rows.first()["bodyBytes"])
            assertEquals("page=2", rows.first()["body"])
            assertEquals("Demo Browser", rows.first()["userAgent"])
            assertEquals(2, (data["serverRecent"] as List<*>).size)
            assertFalse(data.toString().contains("secret"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun matchOnlyExactRequestIdsAcrossRotation() {
        val dir = Files.createTempDirectory("tp-logs")
        try {
            val logs = Files.createDirectory(dir.resolve("access"))
            val reasons = Files.createDirectory(dir.resolve("tickerping-reasons"))
            val id = "a".repeat(32)
            val other = "b".repeat(32)
            Files.writeString(reasons.resolve("info.log.1"), "100000 $id plain_http\n100000 $other invalid_host\n")
            Files.writeString(logs.resolve("access.log"), listOf("-:$id", "invalid_query:$other", "-").joinToString("\n") {
                "99999.100 ::1 FI 400 root v2 0.000 - - $it GET / - Test"
            })
            assertEquals(listOf("", "invalid_query", "plain_http"),
                (readActivity(logs, 100000)["recent"] as List<*>).map { (it as Map<*, *>)["reason"] })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun sevenPerPageAcrossArchives() {
        val dir = Files.createTempDirectory("tp-pages")
        try {
            fun lines(range: IntRange) = range.joinToString("") { "99999.100 ::1 - 404 env GET /$it\n" }
            Files.writeString(dir.resolve("access.log.1"), lines(1..10))
            Files.writeString(dir.resolve("access.log"), lines(11..15))
            fun requests(end: Int) = (readActivity(dir, 100000, end)["recent"] as List<*>)
                .map { (it as Map<*, *>)["request"] }
            assertEquals(3, readActivity(dir, 100000)["pages"])
            assertEquals((15 downTo 9).map { "GET /$it" }, requests(Int.MAX_VALUE))
            assertEquals((8 downTo 2).map { "GET /$it" }, requests(8))
            assertEquals(listOf("GET /1"), requests(1))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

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
