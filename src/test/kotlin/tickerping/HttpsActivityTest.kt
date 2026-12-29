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

    @Test fun rankingUsesLatestRequestPerIpAcrossRotationsAndFilters() {
        val dir = Files.createTempDirectory("tp-top-last")
        try {
            Files.write(dir.resolve("access.log.1"), listOf(
                "99999.100 192.0.2.1 FR 200 admin",
                "99996.100 2001:db8::1 DE 404 other v2http 0.000 - - - GET / - Browser"
            ))
            Files.write(dir.resolve("access.log"), listOf(
                "99998.800 192.0.2.1 FR 404 env v2http 0.000 - - - GET /.env - Browser",
                "99997.000 2001:db8::1 DE 400 other",
                "100001.000 192.0.2.1 FR 200 admin",
                "13600.000 192.0.2.2 FR 200 admin"
            ))
            val blocks = tickerping.admin.BlockIndex(mapOf("192.0.2.1" to "env"))
            for (filter in listOf(null, blocks)) {
                val data = readActivity(dir, 100000, end = 1, blocks = filter)
                val ips = (data["ips"] as List<*>).map { it as Map<*, *> }
                assertEquals(mapOf("192.0.2.1" to 99999L, "2001:db8::1" to 99997L),
                    ips.associate { it["ip"] as String to it["lastRequest"] as Long })
                assertTrue(ips.all { it["count"] == 2 })
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun rankingStatusIsIndependentOfPageSelectionAndCache() {
        val top = (1..10).map { "192.0.2.$it" }
        val activity = mapOf("ips" to top.map { mapOf("ip" to it) },
            "recent" to listOf(mapOf("ip" to "192.0.2.99")))
        val result = tickerping.admin.withTopBlocks(activity) { ips ->
            assertEquals(top, ips)
            tickerping.http.json.readTree("""{"192.0.2.1":{"blocked":true,"bannedAt":123}}""")
        }
        assertTrue("ipBlocks" in result)
        assertFalse("ipBlocks" in activity)
        assertEquals(activity["recent"], result["recent"])
        assertEquals(activity, tickerping.admin.withTopBlocks(activity) { error("offline") })
        assertNull(tickerping.admin.webBans(activity, "192.0.2.98", top.take(1)) { fail("unexpected ban") })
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

    @Test fun nemesIisMatchesLegacyHttpAndNewHttpsPathsOnly() {
        val dir = Files.createTempDirectory("tp-nemes")
        try {
            val variant = "/WScript.Shell/X-Cmd/Windows/WinSxS/test_aspnet_webadmin/default.aspx/"
            val path = "/test/NEMESIIS-RCE/test/System.Environment.MachineName"
            Files.writeString(dir.resolve("access.log"), listOf(
                "other v2http 0.000 - - - GET $variant - Browser",
                "vulnerability v2 0.000 - - - GET $variant - Browser",
                "other v2http 0.000 - - - GET $path - Browser",
                "vulnerability v2 0.000 - - - GET $path - Browser",
                "other v2http 0.000 - - - GET / - $path"
            ).joinToString("\n") { "99999.100 ::1 FI 404 $it" })
            val rows = readActivity(dir, 100000)["recent"] as List<*>
            assertEquals(listOf("http", "vulnerability", "vulnerability", "vulnerability", "vulnerability"), rows.map { (it as Map<*, *>)["kind"] })
            assertEquals("NemesIIS", (rows.last() as Map<*, *>)["vulnerability"])
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun configEndpointsRecognizeCurrentTagsAndHistoricalHttpOnlyOnExactPaths() {
        val dir = Files.createTempDirectory("tp-config")
        try {
            Files.writeString(dir.resolve("access.log"), listOf(
                "apiConfig v2 0.000 - - - POST /api/config - Browser",
                "restSettings v2 0.000 - - - GET /rest/settings - Browser",
                "other v2http 0.000 - - - GET /API/config/?a=b a Browser",
                "other v2http 0.000 - - - GET /rest/settings - Browser",
                "other v2http 0.000 - - - GET /api/configuration - Browser",
                "other v2http 0.000 - - - GET /rest/settings/x - Browser",
                "other v2http 0.000 - - - GET /?next=/rest/settings next Browser"
            ).joinToString("\n") { "99999.100 ::1 FI 404 $it" })
            val rows = readActivity(dir, 100000)["recent"] as List<*>
            assertEquals(List(3) { "http" } + List(4) { "config" }, rows.map { (it as Map<*, *>)["kind"] })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun tbkRequiresDevicePathAndAllFourNames() {
        val dir = Files.createTempDirectory("tp-tbk")
        try {
            val query = java.util.Base64.getEncoder().encodeToString("mdc=a\ncmd=b\nopt=c\nmdb=d".toByteArray())
            Files.writeString(dir.resolve("access.log"), listOf(
                "other v2http 0.000 - - - POST /device.rsp opt,cmd,mdb,mdc,,,, Browser",
                "other v2http 0.000 - - - GET /DEVICE.RSP/ q1:$query Browser",
                "vulnerability v2 0.000 - - - POST /device.rsp q1s:b3B0PWE= Browser",
                "other v2http 0.000 - - - POST /device.rsp opt,cmd,mdb,cmd mdc",
                "other v2http 0.000 - - - GET /device.rsp - Browser",
                "other v2http 0.000 - - - GET /device.rsp.bak opt,cmd,mdb,mdc Browser"
            ).joinToString("\n") { "99999.100 ::1 FI 404 $it" })
            val rows = (readActivity(dir, 100000)["recent"] as List<*>).reversed().map { it as Map<*, *> }
            assertEquals(List(3) { "vulnerability" } + List(3) { "http" }, rows.map { it["kind"] })
            assertEquals(List(3) { "CVE-2024-3721" } + List(3) { null }, rows.map { it["vulnerability"] })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun lapiMatchesRootAndChildrenIncludingLegacyPtz() {
        val dir = Files.createTempDirectory("tp-ptz")
        try {
            Files.writeString(dir.resolve("access.log"), listOf(
                "ptzConfig v2 0.000 - - - POST /LAPI/V1.0/PTZ/CustomProtocal/Configuration - Browser",
                "other v2http 0.000 - - - POST /LAPI/V1.0/PTZ/CustomProtocal/Configuration TaskID Browser",
                "other v2http 0.000 - - - GET /LAPI/V1.0/PTZ/CustomProtocal/Configuration/child - Browser",
                "lapi v2 0.000 - - - PUT /lapi/device - Browser",
                "other v2http 0.000 - - - GET /LAPI - Browser",
                "other v2http 0.000 - - - GET /LAPItest - Browser",
                "other v2http 0.000 - - - GET /?next=/LAPI/test next Browser"
            ).joinToString("\n") { "99999.100 ::1 FI 404 $it" })
            val rows = readActivity(dir, 100000)["recent"] as List<*>
            assertEquals(List(2) { "http" } + List(5) { "cctv" }, rows.map { (it as Map<*, *>)["kind"] })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun cctvRequiresSpecificEquipmentAssets() {
        val dir = Files.createTempDirectory("tp-cctv")
        try {
            Files.writeString(dir.resolve("access.log"), listOf(
                "other v2http 0.000 - - - GET /wmf/base/images/WiseNet_Logo_0.png - Browser",
                "cctv v2 0.000 - - - GET /wmf/base/images/wisenet_icon.ico - Browser",
                "other v2http 0.000 - - - GET /image/loginlogo-dh.jpg/?v=2 - Browser",
                "other v2http 0.000 - - - GET /favicon.ico - Browser",
                "other v2http 0.000 - - - GET /images/logo.png - Browser",
                "other v2http 0.000 - - - GET /?next=/image/loginlogo-dh.jpg - Browser",
                "other v2http 0.000 - - - GET /image/loginlogo-dh.jpg.bak - Browser"
            ).joinToString("\n") { "99999.100 ::1 FI 404 $it" })
            val rows = readActivity(dir, 100000)["recent"] as List<*>
            assertEquals(List(4) { "http" } + List(3) { "cctv" },
                rows.map { (it as Map<*, *>)["kind"] })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun sapUploaderMatchesExactPathAcrossMethodsAndOldLogs() {
        val dir = Files.createTempDirectory("tp-sap")
        val path = "/developmentserver/metadatauploader"
        try {
            Files.writeString(dir.resolve("access.log"), listOf(
                "other v2http 0.000 - - - GET $path - Browser",
                "vulnerability v2 0.000 - - - POST ${path.uppercase()}/?test=1 - Browser",
                "other v2http 0.000 - - - GET $path-more - $path",
                "other v2http 0.000 - - - GET /?next=$path - Browser"
            ).joinToString("\n") { "99999.100 ::1 FI 404 $it" })
            val rows = readActivity(dir, 100000)["recent"] as List<*>
            assertEquals(listOf("http", "http", "vulnerability", "vulnerability"), rows.map { (it as Map<*, *>)["kind"] })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun shellMatchesOnlyExactHttpAndHttpsPaths() {
        val dir = Files.createTempDirectory("tp-shell")
        try {
            Files.writeString(dir.resolve("access.log"), listOf(
                "other v2http 0.000 - - - GET /shell - Browser",
                "vulnerability v2 0.000 - - - POST /SHELL/ - Browser",
                "other v2http 0.000 - - - GET /shellfish - /shell"
            ).joinToString("\n") { "99999.100 ::1 FI 404 $it" })
            val rows = readActivity(dir, 100000)["recent"] as List<*>
            assertEquals(listOf("http", "vulnerability", "vulnerability"), rows.map { (it as Map<*, *>)["kind"] })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun vpnProbeRequiresSstpMethodAndExactPath() {
        val dir = Files.createTempDirectory("tp-vpn")
        try {
            val path = "/sra_{BA195980-CD49-458b-9E23-C84EE0ADCD75}/"
            Files.writeString(dir.resolve("access.log"), listOf(
                "other v2http 0.000 - - - SSTP_DUPLEX_POST $path - -",
                "vpn v2 0.000 - - - SSTP_DUPLEX_POST $path - -",
                "other v2http 0.000 - - - GET $path - -",
                "other v2http 0.000 - - - SSTP_DUPLEX_POST ${path}extra - -"
            ).joinToString("\n") { "99999.100 ::1 FI 404 $it" })
            val rows = readActivity(dir, 100000)["recent"] as List<*>
            assertEquals(listOf("http", "http", "vpn", "vpn"), rows.map { (it as Map<*, *>)["kind"] })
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

    @Test fun queryPreviewsKeepDuplicatesAndNeverDisplayInvalidColumns() {
        val dir = Files.createTempDirectory("tp-query")
        try {
            fun encoded(s: String) = java.util.Base64.getEncoder().encodeToString(s.toByteArray())
            val query = "cmd=show test\ncmd=текст & =\ntoken=***\nempty="
            val fields = listOf("q1:" + encoded(query), "q1s:" + encoded("opt=test"), "q1:!bad",
                "q1:" + encoded("a=x\rbad"), "q1:" + encoded("a=" + "x".repeat(2047)), "!", "-")
            Files.writeString(dir.resolve("access.log"), fields.mapIndexed { i, q ->
                val version = if (i == 0) "v2http" else "v2"
                "99999.100 ::1 FI 404 router $version 0.000 - - - GET /demo $q Demo Browser"
            }.joinToString("\n"))
            val rows = (readActivity(dir, 100000)["recent"] as List<*>).reversed().map { it as Map<*, *> }
            assertEquals(query, rows[0]["parameterPreview"])
            assertEquals(listOf("cmd", "cmd", "token", "empty"), rows[0]["parameters"])
            assertEquals("opt=test", rows[1]["parameterPreview"])
            assertEquals(true, rows[1]["parametersTruncated"])
            assertTrue(rows.slice(2..5).all { it["parametersKnown"] == false && "parameterPreview" !in it })
            assertEquals(true, rows.last()["parametersKnown"])
            assertTrue(rows.all { it["userAgent"] == "Demo Browser" })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun bodyReasonsAreSeparateFromHttpReasonsAndUnknownFieldsStayHidden() {
        val dir = Files.createTempDirectory("tp-body")
        try {
            val body = "action=ping&password=***"
            val encoded = java.util.Base64.getEncoder().encodeToString(body.toByteArray())
            val fields = listOf("masked:$encoded", "h:json", "hidden", "b:$encoded",
                "h:privateData", "b:/w==", "masked:!!")
            Files.writeString(dir.resolve("access.log"), fields.reversed().joinToString("\n") {
                "99999.100 ::1 FI 404 root v2http 0.001 20 $it denied POST / - Demo"
            })
            val rows = (readActivity(dir, 100000)["recent"] as List<*>).map { it as Map<*, *> }
            assertEquals(listOf("masked", "json", "legacy", "plain", "invalid", "invalid", "invalid"),
                rows.map { it["bodyReason"] })
            assertEquals(body, rows.first()["body"])
            assertTrue(rows.all { it["reason"] == "denied" && it["request"] == "POST /" })
            assertFalse(rows.toString().contains("privateData"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun unknownBodyShapesAreBoundedAndKeptSeparateFromRequestMetadata() {
        val dir = Files.createTempDirectory("tp-shape")
        try {
            fun encode(text: String) = "shape:" + java.util.Base64.getEncoder().encodeToString(text.toByteArray())
            val fields = listOf(encode("ptz(zoom 14; tilt -3)"), encode("ptz(***)..."),
                "h:format", encode("bad\nline"), encode("x".repeat(257)), "shape:!!!", encode("<b>"))
            Files.writeString(dir.resolve("access.log"), fields.reversed().joinToString("\n") {
                "99999.100 192.0.2.1 FI 404 lapi v2http 0.001 20 $it - POST /LAPI/ q1:VGFza0lEPTE= Demo"
            })
            val rows = (readActivity(dir, 100000)["recent"] as List<*>).map { it as Map<*, *> }
            assertEquals(listOf("shape", "shape", "format", "invalid", "invalid", "invalid", "invalid"),
                rows.map { it["bodyReason"] })
            assertEquals("ptz(zoom 14; tilt -3)", rows.first()["body"])
            assertEquals("ptz(***)...", rows[1]["body"])
            assertTrue(rows.drop(2).all { it["body"] == "hidden" })
            assertTrue(rows.all { it["parameterPreview"] == "TaskID=1" && it["kind"] == "cctv" })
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
