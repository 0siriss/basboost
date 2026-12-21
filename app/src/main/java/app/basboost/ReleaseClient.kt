package app.basboost

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/** Public GitHub releases only. All failures have Russian user-facing messages. */
class ReleaseClient(context: Context) {
    private val context = context.applicationContext
    private val api = "https://api.github.com/repos/0siriss/basboost/releases"
    private val apkLimit = 100 * 1024 * 1024
    private val firmwareLimit = 8 * 1024 * 1024

    suspend fun latest(): String = io {
        val release = metadata("$api/latest")
        checkedTag(release.getString("tag_name"))
    }

    suspend fun firmware(tag: String): ByteArray = io {
        asset(tag, "BasBoost-esp32c3.bin", firmwareLimit)
    }

    suspend fun apk(tag: String): File = io {
        val bytes = asset(tag, "BasBoost.apk", apkLimit)
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val file = File.createTempFile("release-", ".apk", dir)
        try {
            file.writeBytes(bytes)
            verifyApk(file)
            file
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    /** Opens system confirmation only; after granting permission caller must invoke again. */
    fun install(file: File) {
        try {
            val dir = File(context.cacheDir, "updates").canonicalFile
            require(file.canonicalFile.parentFile == dir && file.isFile) {
                "Установку можно запустить только для загруженного обновления"
            }
            verifyApk(file)
            if (!context.packageManager.canRequestPackageInstalls()) {
                context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                throw IOException("Разрешите установку из этого источника в настройках, затем повторите установку")
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
            context.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            throw IOException("Не удалось открыть установку: ${e.message}", e)
        }
    }

    private fun checkedTag(tag: String): String {
        val match = Regex("v(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)").matchEntire(tag)
            ?: throw IOException("Неверный тег выпуска: требуется v0.3.0 или новее")
        val parts = match.groupValues.drop(1).map {
            it.toIntOrNull() ?: throw IOException("Слишком большой номер версии")
        }
        if (parts[0] == 0 && parts[1] < 3) throw IOException("Выпуск старее v0.3.0")
        return tag
    }

    private fun metadata(url: String): JSONObject {
        val json = JSONObject(String(download(url, 2 * 1024 * 1024), Charsets.UTF_8))
        if (json.optBoolean("draft") || json.optBoolean("prerelease"))
            throw IOException("Черновики и предварительные выпуски не поддерживаются")
        return json
    }

    private fun asset(tag: String, name: String, limit: Int): ByteArray {
        checkedTag(tag)
        val release = metadata("$api/tags/$tag")
        if (release.getString("tag_name") != tag) throw IOException("Тег выпуска не совпадает")
        val assets = release.getJSONArray("assets")
        val matches = (0 until assets.length()).map { assets.getJSONObject(it) }
            .filter { it.optString("name") == name }
        if (matches.size != 1) throw IOException("Файл $name отсутствует или неоднозначен")
        val asset = matches.single()
        val size = asset.getLong("size")
        if (size <= 0 || size > limit) throw IOException("Недопустимый размер файла $name")
        val digest = asset.optString("digest")
        if (!Regex("sha256:[0-9a-fA-F]{64}").matches(digest))
            throw IOException("GitHub не предоставил SHA-256 для $name")
        val url = asset.getString("browser_download_url")
        if (url != "https://github.com/0siriss/basboost/releases/download/$tag/$name")
            throw IOException("Неожиданный адрес файла обновления")
        val bytes = download(url, limit)
        if (bytes.size.toLong() != size) throw IOException("Размер загруженного файла не совпадает")
        val expected = digest.substringAfter(':').chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        if (!MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(bytes)))
            throw IOException("Проверка SHA-256 не пройдена")
        return bytes
    }

    private fun download(address: String, limit: Int): ByteArray {
        var url = URL(address)
        repeat(6) {
            val host = url.host.lowercase()
            if (url.protocol != "https" || url.userInfo != null ||
                (url.port != -1 && url.port != 443) ||
                !(host == "api.github.com" || host == "github.com" || host.endsWith(".githubusercontent.com")))
                throw IOException("Недопустимый адрес HTTPS")
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.setRequestProperty("User-Agent", "BasBoost-Android")
                connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                val status = connection.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")
                        ?: throw IOException("Пустое перенаправление GitHub")
                    url = URL(url, location)
                } else {
                    if (status != 200) throw IOException("Ошибка GitHub HTTP $status")
                    if (connection.contentLengthLong > limit) throw IOException("Файл слишком большой")
                    return connection.inputStream.use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (output.size() > limit - count) throw IOException("Файл слишком большой")
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("Слишком много перенаправлений GitHub")
    }

    @Suppress("DEPRECATION")
    private fun verifyApk(file: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val candidate = pm.getPackageArchiveInfo(file.absolutePath, flags)
            ?: throw IOException("APK повреждён или не распознан")
        val installed = pm.getPackageInfo(context.packageName, flags)
        if (candidate.packageName != context.packageName) throw IOException("APK предназначен для другого приложения")
        fun version(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        if (version(candidate) <= version(installed)) throw IOException("Версия APK должна быть новее установленной")
        fun certificates(info: PackageInfo): Set<String> {
            val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
            return signatures?.map { signature ->
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
            }?.toSet().orEmpty()
        }
        val trusted = certificates(installed)
        if (trusted.isEmpty() || certificates(candidate) != trusted)
            throw IOException("Сертификат подписи APK не совпадает с установленным приложением")
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) {
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw IOException("Не удалось получить обновление: ${e.message}", e) }
    }
}
