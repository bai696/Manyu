package eu.kanade.tachiyomi.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import eu.kanade.tachiyomi.data.translation.ManyuTranslation
import eu.kanade.tachiyomi.data.translation.SecretCipher
import org.json.JSONObject
import java.net.URL
import java.net.InetAddress
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection

internal object TranslationBalanceCheck {
    fun run(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val result = Bundle()
        val config = ManyuTranslation(context).configuration()
        val diagnostic = StringBuilder()
        try {
            check(!config.custom && config.endpoint == "https://api.deepseek.com/chat/completions") {
                "Current backend does not match the built-in DeepSeek endpoint"
            }
            val launch = checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
            val activity = instrumentation.startActivitySync(launch)
            repeat(10) {
                if (!activity.hasWindowFocus()) SystemClock.sleep(150)
            }
            diagnostic.append("readerAppForeground=${activity.hasWindowFocus()} ")
            val preferences = context.getSharedPreferences("manyu_translation", Context.MODE_PRIVATE)
            val authorizedKey = checkNotNull(SecretCipher.decrypt(preferences.getString("encrypted_key", null).orEmpty()))
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val active = connectivity.activeNetwork
            val capabilities = connectivity.getNetworkCapabilities(active)
            diagnostic.append("activeNetwork=${active != null} validated=")
                .append(capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            val domain = "api.deepseek.com"
            val defaultResolution = runCatching { InetAddress.getAllByName(domain).size }
            val activeResolution = runCatching { active?.getAllByName(domain)?.size }
            diagnostic.append(" defaultDns=").append(defaultResolution.getOrNull())
                .append(" activeDns=").append(activeResolution.getOrNull())
            val url = URL("https://api.deepseek.com/user/balance")
            val connection = if (defaultResolution.isFailure && activeResolution.getOrNull() != null) {
                checkNotNull(active).openConnection(url) as HttpsURLConnection
            } else {
                url.openConnection() as HttpsURLConnection
            }
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Authorization", "Bearer $authorizedKey")
            try {
                val status = connection.responseCode
                val model = config.model.takeIf { it.matches(Regex("[a-zA-Z0-9._-]+")) }.orEmpty()
                val summary = StringBuilder("provider=deepseek model=$model HTTP=$status chatCompletions=0")
                var available = false
                if (status == 200) {
                    val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    available = json.getBoolean("is_available")
                    summary.append(" available=$available")
                    val wallets = json.getJSONArray("balance_infos")
                    for (i in 0 until wallets.length()) {
                        val wallet = wallets.getJSONObject(i)
                        val currency = wallet.getString("currency")
                        val remaining = wallet.getString("total_balance").toBigDecimal().toPlainString()
                        summary.append(" balance=$remaining $currency")
                    }
                }
                result.putString("stream", "\n$diagnostic\n$summary\n")
                instrumentation.finish(if (available) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            val resolution = (e as? UnknownHostException)?.message.orEmpty()
            result.putString("stream", "\n$diagnostic\nBalance query did not complete: ${e.javaClass.simpleName} $resolution\n")
            instrumentation.finish(Activity.RESULT_CANCELED, result)
        }
    }
}
