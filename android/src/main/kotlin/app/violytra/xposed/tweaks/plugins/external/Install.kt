package app.violytra.xposed.tweaks.plugins.external

import android.app.Activity
import android.content.Intent
import app.violytra.plugins.PluginErrorCodes
import app.violytra.plugins.PluginManifest
import app.violytra.plugins.PluginSystemError
import app.violytra.plugins.Version
import app.violytra.plugins.external.ExternalManifest
import app.violytra.plugins.external.StagedPlugin
import app.violytra.plugins.external.applyStagedPlugin
import app.violytra.plugins.external.discardStagedPlugin
import app.violytra.plugins.external.stagePluginZip
import app.violytra.plugins.pluginLog
import app.violytra.xposed.*
import app.violytra.xposed.api.HostScope
import app.violytra.xposed.tweaks.plugins.*
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import java.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okio.source

private const val PICK_ZIP_REQUEST_CODE = 0x5256

/** Prefix of the temp directory holding a staged install until the user answers. */
private const val CONFIRM_TMP_PREFIX = ".confirm-"

@Volatile
private var pickZipHooked = false

@Volatile
private var pendingPick: ((Activity, android.net.Uri) -> Unit)? = null

internal class InstallPrompt(
    val token: String,
    val manifest: ExternalManifest,
    /** The installed version this would replace. */
    val replaces: Version?,
)

internal sealed class InstallResult {
    /** A new plugin can load right away. */
    class New(val factory: PluginFactory) : InstallResult()

    /** An update, files are on disk. The new code loads next session. */
    class Updated(val manifest: ExternalManifest, val version: Version) : InstallResult()
}

private val pendingInstallsLock = Any()

/** Staged sideload installs, keyed by single-use token. */
private val pendingInstalls = mutableMapOf<String, StagedPlugin>()

/**
 * Opens the document picker for a plugin ZIP, extracts and validates it, then runs [onReady].
 *
 * The callback sends the confirmation event to JS, which calls [confirmPluginInstall] to apply or discard.
 * A new pick discards the previous staged install if there is one.
 */
context(host: HostScope)
internal fun promptInstallPlugin(
    installedVersion: (String) -> Version?,
    /** Throws when the staged plugin must not be installed. */
    requireInstallable: (String) -> Unit,
    onReady: (Result<InstallPrompt>) -> Unit,
) {
    if (!pickZipHooked) {
        pickZipHooked = true

        Activity::class.java.method(
            "onActivityResult",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Intent::class.java,
        ).hook {
            after {
                if (args[0] as Int != PICK_ZIP_REQUEST_CODE) return@after

                val callback = synchronized(pendingInstallsLock) {
                    val cb = pendingPick ?: return@after
                    pendingPick = null
                    cb
                }

                val uri = (args[2] as? Intent)?.data
                if (args[1] as Int != Activity.RESULT_OK || uri == null) return@after

                callback(thisObject as Activity, uri)
            }
        }
    }

    val pickCallback: (Activity, android.net.Uri) -> Unit = { activity, uri ->
        pluginJobScope.launch(Dispatchers.IO) {
            val paths = pluginPaths(host.appInfo.dataDir)

            val result = runCatching {
                discardPendingInstalls(host.appInfo.dataDir)

                val token = UUID.randomUUID().toString()
                val input = activity.contentResolver.openInputStream(uri)
                    ?: throw PluginSystemError(PluginErrorCodes.STORAGE_FAILED, "Unable to open $uri")

                val staged = input.use { stream ->
                    stagePluginZip(paths, "$CONFIRM_TMP_PREFIX$token") { it.writeAll(stream.source()) }
                }

                try {
                    requireInstallable(staged.manifest.id)
                } catch (e: Throwable) {
                    discardStagedPlugin(paths, staged)
                    throw e
                }

                synchronized(pendingInstallsLock) { pendingInstalls[token] = staged }
                InstallPrompt(token, staged.manifest, replaces = installedVersion(staged.manifest.id))
            }.onFailure { pluginLog.e("Failed to stage plugin from $uri", it) }

            onReady(result)
        }
    }

    val launched = synchronized(pendingInstallsLock) {
        if (pendingPick != null) false else {
            pendingPick = pickCallback
            true
        }
    }
    if (!launched) {
        onReady(Result.failure(PluginSystemError(PluginErrorCodes.NOT_ALLOWED, "Another plugin install prompt is already pending")))
        return
    }

    try {
        host.withAppActivity { activity ->
            activity.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                },
                PICK_ZIP_REQUEST_CODE,
            )
        }
    } catch (e: Throwable) {
        synchronized(pendingInstallsLock) { pendingPick = null }
        onReady(Result.failure(e))
    }
}

/**
 * Applies or discards a staged sideload install.
 * Unknown/stale token, or a decline discards the staged files.
 *
 * @return The applied [InstallResult], or `null` when nothing was applied.
 */
internal fun confirmPluginInstall(
    token: String,
    accepted: Boolean,
    dataDir: String,
    knownManifests: Map<String, PluginManifest>,
    isUpdate: (String) -> Boolean,
): InstallResult? {
    val paths = pluginPaths(dataDir)
    val staged = synchronized(pendingInstallsLock) { pendingInstalls.remove(token) }
    if (staged == null || !accepted) {
        staged?.let { discardStagedPlugin(paths, it) }
        return null
    }

    val dir = try {
        applyStagedPlugin(paths, staged)
    } catch (e: Throwable) {
        discardStagedPlugin(paths, staged)
        throw e
    }

    return if (isUpdate(staged.manifest.id)) {
        InstallResult.Updated(staged.manifest, Version.parse(staged.manifest.version))
    } else {
        InstallResult.New(readExternalPluginDir(dir.toFile(), knownManifests))
    }
}

private fun discardPendingInstalls(dataDir: String) {
    val staged = synchronized(pendingInstallsLock) {
        val copy = pendingInstalls.values.toList()
        pendingInstalls.clear()
        copy
    }
    val paths = pluginPaths(dataDir)
    for (item in staged) discardStagedPlugin(paths, item)
}

/**
 * Downloads a plugin ZIP from [url], stages it, and runs [onReady] with the same confirmation
 * token flow as [promptInstallPlugin].
 */
context(host: HostScope)
internal fun promptInstallFromUrl(
    url: String,
    installedVersion: (String) -> Version?,
    requireInstallable: (String) -> Unit,
    onReady: (Result<InstallPrompt>) -> Unit,
) {
    pluginJobScope.launch(Dispatchers.IO) {
        val paths = pluginPaths(host.appInfo.dataDir)
        val result = runCatching {
            discardPendingInstalls(host.appInfo.dataDir)

            val token = UUID.randomUUID().toString()
            val response = httpClient.get(url) {
                timeout { requestTimeoutMillis = 60_000L }
            }
            response.refusedHttpsDowngradeTarget()?.let {
                throw PluginSystemError(
                    PluginErrorCodes.INSTALL_FAILED,
                    "$url redirects to insecure $it. The host should enforce HTTPS.",
                )
            }
            if (response.status != HttpStatusCode.OK) {
                throw PluginSystemError(
                    PluginErrorCodes.INSTALL_FAILED,
                    "Failed to download plugin: ${response.status}",
                )
            }
            val bytes: ByteArray = response.body()

            val staged = stagePluginZip(paths, "$CONFIRM_TMP_PREFIX$token") { it.write(bytes) }

            try {
                requireInstallable(staged.manifest.id)
            } catch (e: Throwable) {
                discardStagedPlugin(paths, staged)
                throw e
            }

            synchronized(pendingInstallsLock) { pendingInstalls[token] = staged }
            InstallPrompt(token, staged.manifest, replaces = installedVersion(staged.manifest.id))
        }.onFailure { pluginLog.e("Failed to stage plugin from $url", it) }

        onReady(result)
    }
}
