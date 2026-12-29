package tickerping.config

import java.nio.file.Path
import java.time.Duration
import tickerping.market.Market
import tickerping.ranking.TopPeriod

internal const val defaultDailyThreshold = "2"
internal class AdminConfig(val user: String, val password: String, val certificateProof: String? = null)
internal class DatabaseConfig(val url: String, val password: String?)
internal class TelegramConfig(val token: String, val adminId: Long, val gatewaySecret: String? = null)
internal class MonitoringConfig(
    val markets: Set<Market>,
    val retentionDays: Int,
    val alpacaKey: String,
    val alpacaSecret: String,
    val stockDir: Path
)

internal class AppConfig(
    val database: DatabaseConfig,
    val telegram: TelegramConfig?,
    val monitoring: MonitoringConfig,
    val bindHost: String,
    val logDir: Path,
    val admin: AdminConfig? = null,
    val storageInterval: Duration = Duration.ofHours(1),
    val shutdownGrace: Duration = Duration.ofSeconds(15)
) {
    companion object {
        fun parse(env: Map<String, String>): AppConfig {
            val markets = (env["ENABLED_MARKETS"] ?: "MOEX").split(',')
                .map { Market.valueOf(it.trim().uppercase()) }.toSet()
            val token = env["TELEGRAM_TOKEN"].orEmpty()
            val chat = env["TELEGRAM_CHAT_ID"].orEmpty()
            val gatewaySecret = env["TELEGRAM_GATEWAY_SECRET"]?.takeIf { it.isNotBlank() }
            val bind = env["HTTP_BIND_HOST"] ?: "0.0.0.0"
            if (gatewaySecret != null) {
                require(bind == "127.0.0.1" && token.isNotBlank() && gatewaySecret.matches(Regex("[a-fA-F0-9]{64}"))) {
                    "Gateway requires HTTP_BIND_HOST=127.0.0.1, a Telegram bot and a 64-digit hex secret"
                }
            }
            val telegram = if (token.isBlank() && chat.isBlank()) null else {
                val id = chat.toLongOrNull()
                require(token.isNotBlank() && id != null && id > 0) { "Задайте TELEGRAM_TOKEN и TELEGRAM_CHAT_ID" }
                TelegramConfig(token, id, gatewaySecret)
            }
            val key = env["ALPACA_KEY"].orEmpty()
            val secret = env["ALPACA_SECRET"].orEmpty()
            require(Market.US !in markets || (key.isNotBlank() && secret.isNotBlank())) {
                "US requires ALPACA_KEY and ALPACA_SECRET"
            }
            val url = env["JDBC_URL"] ?: "jdbc:postgresql://db:5432/tickerping?connectTimeout=3&socketTimeout=15"
            require(url.startsWith("jdbc:postgresql:")) { "Invalid JDBC_URL" }
            require(bind.isNotBlank()) { "Invalid HTTP_BIND_HOST" }
            val user = env["ADMIN_USER"].orEmpty()
            val password = env["ADMIN_PASSWORD"].orEmpty()
            val admin = if (user.isEmpty() && password.isEmpty()) null else {
                require(user.isNotBlank() && ':' !in user && password.isNotBlank()) { "Invalid admin credentials" }
                val proof = env["ADMIN_CERT_PROOF"]
                require(proof == null || (bind == "127.0.0.1" && proof.matches(Regex("[a-f0-9]{64}")))) {
                    "Certificate login requires loopback binding and a dedicated 64-digit hex proof"
                }
                AdminConfig(user, password, proof)
            }
            return AppConfig(
                DatabaseConfig(url, env["POSTGRES_PASSWORD"]), telegram,
                MonitoringConfig(
                    markets, priceRetentionDays(env["PRICE_RETENTION_DAYS"]), key, secret,
                    Path.of(env["STOCK_LIST_DIR"] ?: "config/stocks")
                ),
                bind, Path.of(env["TICKERPING_LOG_DIR"] ?: "logs"), admin
            )
        }
    }
}

internal val appConfig by lazy { AppConfig.parse(System.getenv()) }

internal fun priceRetentionDays(value: String?): Int {
    if (value == null) return 45
    val days = value.trim().toIntOrNull()
    require(days != null && days >= TopPeriod.MONTH.days) {
        "PRICE_RETENTION_DAYS must be an integer of at least ${TopPeriod.MONTH.days}"
    }
    return days
}
