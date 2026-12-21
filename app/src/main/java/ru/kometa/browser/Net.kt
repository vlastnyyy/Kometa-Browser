package ru.kometa.browser

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

object Net {
    val pool: ExecutorService = Executors.newCachedThreadPool()

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    fun get(url: String, timeoutMs: Int = 4000): ByteArray? {
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", UA)
            if (c.responseCode != 200) {
                c.disconnect()
                return null
            }
            val b = c.inputStream.use { it.readBytes() }
            c.disconnect()
            b
        } catch (e: Exception) {
            null
        }
    }

    private fun parseSuggest(b: ByteArray?): List<String> {
        if (b == null) return emptyList()
        return try {
            val a = JSONArray(String(b, Charsets.UTF_8)).getJSONArray(1)
            (0 until minOf(a.length(), 7)).map { a.getString(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // Яндекс, Google и DuckDuckGo спрашиваются одновременно, побеждает первый ответивший.
    // Яндексу даём фору, чтобы его подсказки были в приоритете.
    fun suggest(q: String): List<String> {
        val sources = listOf(
            0L to "https://suggest.yandex.ru/suggest-ff.cgi?part=${enc(q)}&uil=ru&n=7",
            250L to "https://suggestqueries.google.com/complete/search?client=firefox&hl=ru&q=${enc(q)}",
            600L to "https://duckduckgo.com/ac/?q=${enc(q)}&type=list"
        )
        val queue = LinkedBlockingQueue<List<String>>()
        for ((delay, url) in sources) {
            pool.execute {
                try {
                    if (delay > 0) Thread.sleep(delay)
                    queue.put(parseSuggest(get(url, 3000)))
                } catch (e: Exception) {
                    queue.put(emptyList())
                }
            }
        }
        val deadline = System.currentTimeMillis() + 4000
        var got = 0
        while (got < sources.size) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            val r = queue.poll(left, TimeUnit.MILLISECONDS) ?: break
            got++
            if (r.isNotEmpty()) return r
        }
        return emptyList()
    }

    private fun isRu(t: String): Boolean {
        var cyr = 0
        var lat = 0
        for (c in t) {
            if (c in '\u0400'..'\u04FF') cyr++ else if (c in 'a'..'z' || c in 'A'..'Z') lat++
        }
        return cyr > 2 && cyr > lat * 2
    }

    // null = ошибка, "" = текст уже на русском
    fun translate(text: String): String? {
        if (isRu(text)) return ""
        val g = get("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ru&dt=t&q=${enc(text)}", 8000)
        if (g != null) {
            try {
                val v = JSONArray(String(g, Charsets.UTF_8))
                if (v.optString(2) == "ru") return ""
                val a = v.getJSONArray(0)
                val sb = StringBuilder()
                for (i in 0 until a.length()) {
                    val e = a.getJSONArray(i)
                    if (!e.isNull(0)) sb.append(e.getString(0))
                }
                if (sb.isNotEmpty()) return sb.toString()
            } catch (e: Exception) {
            }
        }
        val m = get("https://api.mymemory.translated.net/get?q=${enc(text)}&langpair=Autodetect%7Cru", 8000)
        if (m != null) {
            try {
                val s = JSONObject(String(m, Charsets.UTF_8)).getJSONObject("responseData").getString("translatedText")
                if (s.isNotEmpty()) return s
            } catch (e: Exception) {
            }
        }
        return null
    }

    // Онлайн-голос на случай, если в телефоне нет русского. Возвращает mp3 в base64.
    fun tts(text: String): String? {
        val b = get("https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=ru&q=${enc(text)}", 10000)
            ?: return null
        if (b.size < 500) return null
        return Base64.encodeToString(b, Base64.NO_WRAP)
    }
}

object Ads {
    private val hosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
        "adsystem.com", "amazon-adsystem.com", "adnxs.com", "rubiconproject.com", "pubmatic.com",
        "criteo.com", "criteo.net", "taboola.com", "outbrain.com", "adfox.ru", "adriver.ru",
        "an.yandex.ru", "yandexadexchange.net", "moatads.com", "scorecardresearch.com",
        "adform.net", "smartadserver.com", "openx.net", "mgid.com", "teads.tv", "adsrvr.org",
        "popads.net", "propellerads.com", "exoclick.com", "juicyads.com"
    )

    fun blocked(host: String?): Boolean {
        if (host == null) return false
        return hosts.any { host == it || host.endsWith(".$it") }
    }
}
