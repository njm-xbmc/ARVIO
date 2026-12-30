package com.arflix.tv.b2b

import android.content.Context
import android.os.Build
import com.arflix.tv.data.repository.IptvPlaylistEntry
import com.arflix.tv.data.repository.PartnerIptvDelivery
import com.arflix.tv.data.repository.PartnerPermissions
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * B2B ARVIO: the provider's panel (schumway.co.uk/b2b_arvio). The viewer signs in with their line; the panel gives
 * the app its Live TV lines (Xtream login or M3U lines, extra playlists, guides), its add-ons (B2B Vod with the VIP
 * list, Plex and Jellyfin, the panel's stream add-ons and Live TV add-ons) and the TMDB key.
 *
 * They reach the app as ARVIO's own "managed by your provider" package ([PartnerIptvDelivery]): the lines and add-ons
 * are never shown or stored in the editable settings, and adding or changing connections is switched off.
 *
 * The panel's address and key come from assets/b2b/panel.json, put in when the APK is signed (never in the source).
 */
object B2B {
    private data class Config(val url: String, val key: String)

    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS).build()
    }

    private val config: Config? by lazy {
        runCatching {
            val o = JSONObject(app.assets.open("b2b/panel.json").bufferedReader().use { it.readText() })
            Config(o.getString("url").trim().trimEnd('/'), o.getString("key").trim())
                .takeIf { it.url.startsWith("http") && it.key.isNotEmpty() }
        }.getOrNull()
    }

    private val prefs get() = app.getSharedPreferences("b2b_panel", Context.MODE_PRIVATE)

    /** This build is tied to a panel: lines and add-ons come only from it. */
    val enabled: Boolean get() = ::app.isInitialized && config != null

    /** Shown instead of the app when the subscription has ended or the device was blocked. */
    data class Stop(val title: String, val message: String, val support: String? = null)

    private val _signedIn = MutableStateFlow(false)
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()
    private val _stopped = MutableStateFlow<Stop?>(null)
    val stopped: StateFlow<Stop?> = _stopped.asStateFlow()
    private val _signedOutMessage = MutableStateFlow<String?>(null)
    val signedOutMessage: StateFlow<String?> = _signedOutMessage.asStateFlow()

    /** The panel's last answer (lines, add-ons, key), kept so the app still works offline. */
    private val _payload = MutableStateFlow<JSONObject?>(null)
    val payload: StateFlow<JSONObject?> = _payload.asStateFlow()

    /** Stands in for an ARVIO account: managed packages belong to the signed-in line. */
    private val _account = MutableStateFlow<String?>(null)
    val account: StateFlow<String?> = _account.asStateFlow()

    val user: String? get() = if (::app.isInitialized) prefs.getString("user", null) else null

    /** The panel's TMDB key (TMDB is reached directly with it, not through ARVIO's servers). */
    val tmdbKey: String
        get() = _payload.value?.optString("tmdb")?.trim().orEmpty()

    fun init(context: Context) {
        app = context.applicationContext
        if (!enabled) return
        val u = prefs.getString("user", null)
        val p = prefs.getString("pass", null)
        if (u != null && p != null) {
            _payload.value = prefs.getString("payload", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
            _account.value = accountFor(u)
            _signedIn.value = true
            scope.launch { runCatching { check() } }
        }
    }

    private fun accountFor(user: String) = "b2b-" + sha(user.lowercase()).take(24)

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun deviceId(): String = prefs.getString("device", null)
        ?: java.util.UUID.randomUUID().toString().replace("-", "").also { prefs.edit().putString("device", it).apply() }

    private val version: String
        get() = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()

    private suspend fun post(path: String, fields: Map<String, String>): JSONObject = withContext(Dispatchers.IO) {
        val c = config ?: error("No panel")
        val body = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        val req = Request.Builder().url("${c.url}/api/$path").post(body).header("X-Forge-Key", c.key)
            .header("User-Agent", "B2BArvio/$version").build()
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            runCatching { JSONObject(text) }.getOrElse { throw java.io.IOException("The service answered HTTP ${r.code}") }
        }
    }

    private fun fields(user: String, pass: String) = mapOf(
        "user" to user, "pass" to pass, "device" to deviceId(),
        "model" to "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(80), "version" to version,
    )

    /** Signs in; null when it worked, else the message to show. */
    suspend fun login(user: String, pass: String): String? {
        val u = user.trim()
        val j = runCatching { post("login.php", fields(u, pass)) }
            .getOrElse { return "Couldn't reach the service. Check your internet and try again." }
        if (!j.optBoolean("ok")) return j.optString("message").ifBlank { "Sign-in failed. Try again." }
        prefs.edit().putString("user", u).putString("pass", pass).apply()
        keep(j)
        _account.value = accountFor(u)
        _stopped.value = null
        _signedOutMessage.value = null
        _signedIn.value = true
        return null
    }

    @Volatile private var lastCheck = 0L

    /** When the app comes back: the panel's current lines, at most every 10 minutes. */
    fun checkSoon() {
        if (!enabled || !_signedIn.value) return
        val now = System.currentTimeMillis()
        if (now - lastCheck < 10 * 60_000L) return
        scope.launch { runCatching { check() } }
    }

    /** At start and when coming back: the panel's current lines and add-ons, or whether the line has ended. */
    suspend fun check() {
        val u = prefs.getString("user", null) ?: return
        val p = prefs.getString("pass", null) ?: return
        lastCheck = System.currentTimeMillis()
        val j = runCatching { post("check.php", fields(u, p)) }.getOrNull() ?: return   // offline: keep what's stored
        when (j.optString("status")) {
            "ok" -> { _stopped.value = null; if (j.has("server")) keep(j) }
            "expired" -> _stopped.value = Stop(j.optString("title").ifBlank { "Subscription expired" },
                j.optString("message").ifBlank { "Your subscription has ended. Contact your provider to renew." },
                j.optString("support").ifBlank { null })
            "blocked" -> _stopped.value = Stop("Device blocked",
                j.optString("message").ifBlank { "This device has been blocked. Contact your provider." })
            "signed_out" -> signOut(j.optString("message").ifBlank { null })
        }
    }

    private fun keep(j: JSONObject) {
        // Only what the app uses is kept (the panel also sends things meant for its other apps).
        val keep = JSONObject()
        for (k in listOf("server", "type", "name", "epg", "extras", "vod", "live_addons", "plugins", "tmdb", "account")) {
            if (j.has(k)) keep.put(k, j.get(k))
        }
        prefs.edit().putString("payload", keep.toString()).apply()
        _payload.value = keep
    }

    fun signOut(message: String? = null) {
        prefs.edit().remove("user").remove("pass").remove("payload").apply()
        _payload.value = null
        _account.value = null
        _signedOutMessage.value = message
        _stopped.value = null
        _signedIn.value = false
    }

    /**
     * The panel's answer as ARVIO's managed package: its Live TV lines, and its add-ons as services (installed and
     * locked by [com.arflix.tv.data.repository.PartnerDeliveryRepository]). Viewers can still arrange Home, the
     * look and the player; they can't add or change connections.
     */
    internal fun delivery(j: JSONObject, now: Long = System.currentTimeMillis()): PartnerIptvDelivery {
        val u = prefs.getString("user", null).orEmpty()
        val p = prefs.getString("pass", null).orEmpty()
        val org = "b2b"
        val lists = mutableListOf<IptvPlaylistEntry>()
        val name = j.optString("name").ifBlank { "My TV" }
        val server = j.optString("server").trim()
        val guide = j.optString("epg").trim()
        if (server.isNotEmpty()) {
            if (j.optString("type") == "m3u") {
                lists += IptvPlaylistEntry(id = "partner-$org-main", name = name, m3uUrl = server, epgUrl = guide)
            } else {
                val base = server.toHttpUrlOrNull()
                if (base != null) {
                    val path = base.encodedPath.replace(Regex("/(player_api\\.php|get\\.php)/?$"), "").trimEnd('/')
                    val m3u = base.newBuilder().encodedPath("$path/get.php").query(null)
                        .addQueryParameter("username", u).addQueryParameter("password", p)
                        .addQueryParameter("type", "m3u_plus").addQueryParameter("output", "ts").build()
                    val epg = guide.ifBlank {
                        base.newBuilder().encodedPath("$path/xmltv.php").query(null)
                            .addQueryParameter("username", u).addQueryParameter("password", p).build().toString()
                    }
                    lists += IptvPlaylistEntry(id = "partner-$org-main", name = name, m3uUrl = m3u.toString(), epgUrl = epg)
                }
            }
        }
        j.optJSONArray("extras")?.objects()?.forEach { e ->
            val url = e.optString("url").trim()
            if (url.startsWith("http")) lists += IptvPlaylistEntry(id = "partner-$org-x" + e.optString("id").filter { it.isLetterOrDigit() },
                name = e.optString("name").ifBlank { "More channels" }, m3uUrl = url, epgUrl = e.optString("epg").trim())
        }
        // Add-ons: B2B Vod first (lists, VIP, Plex/Jellyfin, scoring), then the panel's own add-ons, then Live TV add-ons.
        val urls = buildList {
            val v = j.optJSONObject("vod")
            if (v != null && v.optBoolean("on")) v.optString("url").takeIf { it.startsWith("http") }?.let { add(it) }
            v?.optJSONArray("addons")?.objects()?.forEach { a -> a.optString("url").takeIf { it.startsWith("http") }?.let { add(it) } }
            j.optJSONArray("live_addons")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.startsWith("http") }.forEach { add(it) } }
        }.distinct()
        val services = urls.mapIndexed { i, url ->
            JsonObject().apply {
                addProperty("kind", "addon")
                addProperty("id", "addon$i-" + sha(url).take(10))
                addProperty("url", url)
            }
        }
        return PartnerIptvDelivery(
            revision = (sha(j.toString() + u).take(7).toLong(16) and 0x7fffffff).toInt(),
            // The panel decides when a line ends (checked at every start); the package itself doesn't lapse offline.
            expiresAt = now + 30L * 24 * 60 * 60_000L,
            playlists = lists,
            organizationId = org,
            permissions = PartnerPermissions(editCatalogs = true, addConnections = false, editAppearance = true,
                editPlayback = true, editMetadata = false),
            additionalServices = services,
        )
    }

    /** The panel's Nuvio plugin repositories (manifest links), installed as the app's Plugins. */
    fun pluginRepos(j: JSONObject): List<String> = j.optJSONArray("plugins")?.let { a ->
        (0 until a.length()).map { a.optString(it).trim() }.filter { it.startsWith("http") }.distinct()
    }.orEmpty()

    /** Server addresses, logins and add-on links taken out of anything shown or sent (errors, logs, reports). */
    fun scrub(text: String?): String {
        if (text.isNullOrEmpty() || !enabled) return text.orEmpty()
        var t: String = text
        val j = _payload.value
        val secrets = buildList {
            j?.optString("server")?.trim()?.takeIf { it.isNotEmpty() }?.let { s ->
                add(s); s.toHttpUrlOrNull()?.host?.let { add(it) }
            }
            j?.optJSONArray("extras")?.objects()?.forEach { e -> e.optString("url").toHttpUrlOrNull()?.host?.let { add(it) } }
            user?.takeIf { it.length >= 3 }?.let { add(it) }
            prefs.getString("pass", null)?.takeIf { it.length >= 3 }?.let { add(it) }
            config?.url?.toHttpUrlOrNull()?.host?.let { add(it) }
        }.sortedByDescending { it.length }
        for (s in secrets) t = t.replace(s, "•••", ignoreCase = true)
        // Any other web address (add-on links carry personal codes): only "a server" is said.
        t = t.replace(Regex("https?://[^\\s\"'<>]+"), "(server)")
        return t
    }

    /** Problem reports go to the panel's app log, never to ARVIO's servers. */
    suspend fun sendLog(text: String): String? = withContext(Dispatchers.IO) {
        val c = config ?: return@withContext null
        val code = "LOG-" + (1..6).map { "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".random() }.joinToString("")
        runCatching {
            val text2 = "# ${Build.MANUFACTURER} ${Build.MODEL} · B2B ARVIO $version\n\n" + scrub(text).takeLast(500_000)
            val req = Request.Builder().url("${c.url}/api/applog.php").header("X-Forge-Key", c.key).header("X-Log-Code", code)
                .header("X-Log-User", user.orEmpty()).post(text2.toRequestBody("text/plain".toMediaType())).build()
            http.newCall(req).execute().use { if (it.isSuccessful) code else null }
        }.getOrNull()
    }

    /** Where updates come from: the panel's releases (like the panel's other apps). */
    val releasesUrl: String? get() = config?.let { "${it.url}/api/releases.php" }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
}
