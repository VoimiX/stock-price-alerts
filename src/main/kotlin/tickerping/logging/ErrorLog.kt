package tickerping.logging

import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.apache.commons.io.input.ReversedLinesFileReader
import tickerping.config.appConfig

internal val errorLog = ErrorLog(appConfig.logDir)

internal class ErrorLog(private val directory: Path) {
    private val time = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(ZoneId.of("Europe/Moscow"))
    private val header = Regex("""^(\S+Z) ((?:WARN|ERROR) correlationId=[\w-]+ .+)$""")
    private val files = listOf("tickerping.log") + (1..4).map { "tickerping.$it.log" }

    fun report(): String = try {
        val original = activeFileKey()
        val snapshot = readLatest()
        // Retry if the active file was renamed during a read across archives.
        val entries = if (original == activeFileKey()) snapshot else readLatest()
        if (entries.isEmpty()) "В журнале нет предупреждений и ошибок."
        else entries.joinToString("\n\n", prefix = "WARN и ERROR · МСК · последние записи\n\n")
    } catch (e: IOException) {
        log.warn("Не удалось прочитать журнал", e)
        "Не удалось прочитать журнал. Попробуйте позже."
    }

    private fun activeFileKey(): Any? = try {
        Files.readAttributes(directory.resolve(files.first()), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
    } catch (_: NoSuchFileException) {
        null
    }

    private fun readLatest(): List<String> {
        val entries = mutableListOf<String>()
        for (name in files) {
            val file = directory.resolve(name)
            if (Files.notExists(file)) continue
            try {
                ReversedLinesFileReader.builder().setPath(file).setCharset(Charsets.UTF_8).get().use { reader ->
                    while (entries.size < 10) {
                        val line = reader.readLine() ?: break
                        val match = header.matchEntire(line) ?: continue
                        val at = runCatching { Instant.parse(match.groupValues[1]) }.getOrNull() ?: continue
                        entries.add("${time.format(at)} ${match.groupValues[2]}".take(320))
                    }
                }
            } catch (_: NoSuchFileException) {
                // A rotation can move an archive between the check and open.
                continue
            }
            if (entries.size == 10) break
        }
        return entries
    }
}
