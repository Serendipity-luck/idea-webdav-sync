package local.idea.webdav.sync

import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.keymap.ex.KeymapManagerEx
import com.intellij.openapi.util.ShutDownTracker
import com.intellij.openapi.util.SystemInfoRt
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Service(Service.Level.APP)
internal class SyncApplication : Disposable {
    private data class Pending(val context: SyncStore.Context, val plan: SyncPlan.Resolved)

    val client = WebDavClient()

    private val lock = ReentrantLock()
    @Volatile private var pending: Pending? = null

    fun hasPending(): Boolean = pending != null

    fun <T> withAvailableStore(work: (SyncStore) -> T): T {
        if (!lock.tryLock()) {
            throw IOException("Another settings synchronization is running")
        }
        try {
            if (pending != null) {
                throw IOException("A settings synchronization is waiting for IDE exit")
            }
            return work(SyncStore(PathManager.getConfigDir()))
        } finally {
            lock.unlock()
        }
    }

    fun queue(context: SyncStore.Context, plan: SyncPlan.Resolved) = withAvailableStore { store ->
        store.verifyBaseline(context, plan)
        pending = Pending(context, plan)
    }

    fun cancel() = lock.withLock {
        pending = null
    }

    fun scheduleAfterSave() {
        val operation = lock.withLock {
            val approved = pending
            pending = null
            approved
        } ?: return
        val config = PathManager.getConfigDir()
        val logger = Logger.getInstance(SyncApplication::class.java)
        val store = try {
            SyncStore(config)
        } catch (error: IOException) {
            logger.warn("Could not access settings synchronization state", error)
            return
        }
        val state = try {
            IdeSchemeState.capture(operation.plan.scope())
        } catch (error: Exception) {
            store.recordFailure(error)
            logger.warn("Could not inspect active schemes for synchronization", error)
            return
        }
        // appWillBeClosed runs after final settings save; ShutDownTracker runs after container disposal.
        ShutDownTracker.getInstance().registerShutdownTask {
            try {
                store.applyOnExit(operation.context, operation.plan, state)
            } catch (error: Exception) {
                logger.warn("Could not apply WebDAV settings during IDE shutdown", error)
            }
        }
    }

    override fun dispose() {
        client.close()
    }

    companion object {
        fun instance(): SyncApplication =
            ApplicationManager.getApplication().getService(SyncApplication::class.java)
    }
}

class SyncExitListener : AppLifecycleListener {
    override fun appWillBeClosed(isRestart: Boolean) {
        ApplicationManager.getApplication()
            .getServiceIfCreated(SyncApplication::class.java)
            ?.scheduleAfterSave()
    }
}

internal object IdeSchemeState {
    fun names(scope: Set<SyncCategory>): Map<SyncCategory, String> = buildMap {
        if (SyncCategory.KEYMAPS in scope) {
            put(SyncCategory.KEYMAPS, KeymapManagerEx.getInstanceEx().activeKeymap.name)
        }
        if (SyncCategory.COLORS in scope) {
            put(SyncCategory.COLORS, EditorColorsManager.getInstance().globalScheme.name)
        }
    }

    fun capture(scope: Set<SyncCategory>): Map<SyncCategory, ActiveSchemeSettings.State> = buildMap {
        if (SyncCategory.KEYMAPS in scope) {
            val keymaps = KeymapManagerEx.getInstanceEx()
            put(
                SyncCategory.KEYMAPS,
                option(keymaps, keymaps.activeKeymap.name, keymaps.allKeymaps.map { it.name }.toSet())
            )
        }
        if (SyncCategory.COLORS in scope) {
            val colors = EditorColorsManager.getInstance()
            val currentName = colors.globalScheme.name
            val available = buildSet {
                fun addWithBundledBase(name: String) {
                    add(name)
                    if (name.startsWith(ActiveSchemeSettings.USER_SCHEME_PREFIX)) {
                        val bundledBase = name.removePrefix(ActiveSchemeSettings.USER_SCHEME_PREFIX)
                        if (colors.getScheme(bundledBase)?.isReadOnly == true) {
                            add(bundledBase)
                        }
                    }
                }
                colors.allSchemes.forEach { addWithBundledBase(it.name) }
                addWithBundledBase(currentName)
            }
            put(SyncCategory.COLORS, option(colors, currentName, available))
        }
    }

    private fun option(manager: Any, current: String, available: Set<String>): ActiveSchemeSettings.State {
        val storage = manager.javaClass.getAnnotation(State::class.java)?.storages?.single()
            ?: throw IOException("Unexpected storage for active scheme")
        val spec = storage.value
        if (spec.isBlank() || spec.startsWith("$") || spec.contains("..") || spec.contains('\\')) {
            throw IOException("Unexpected storage path specification for active scheme")
        }
        val optionsDir = PathManager.getOptionsDir()
        // PER_OS storages take precedence over legacy root options files.
        val file = if (storage.roamingType == RoamingType.PER_OS) {
            optionsDir.resolve(perOsSettingsFolder()).resolve(spec)
        } else {
            optionsDir.resolve(spec)
        }
        return ActiveSchemeSettings.State(file, current, available)
    }

    private fun perOsSettingsFolder(): String = when {
        SystemInfoRt.isMac -> "mac"
        SystemInfoRt.isWindows -> "windows"
        SystemInfoRt.isLinux -> "linux"
        SystemInfoRt.isFreeBSD -> "freebsd"
        SystemInfoRt.isUnix -> "unix"
        else -> "other_os"
    }
}
