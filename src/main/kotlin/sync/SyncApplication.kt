package sync

import com.intellij.configurationStore.getOsDependentStorage
import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.impl.stores.IComponentStore
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.impl.EditorColorsManagerImpl
import com.intellij.openapi.keymap.ex.KeymapManagerEx
import com.intellij.openapi.util.ShutDownTracker
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Service(Service.Level.APP)
internal class SyncApplication {
    private data class Pending(val context: SyncStore.Context, val plan: SyncPlan.Resolved)

    private val lock = ReentrantLock()
    @Volatile private var pending: Pending? = null

    fun hasPending() = pending != null

    fun <T> withAvailableStore(work: (SyncStore) -> T): T {
        if (!lock.tryLock()) throw IOException("Another settings synchronization is running")
        try {
            if (pending != null) throw IOException("A settings synchronization is waiting for IDE exit")
            return work(SyncStore(PathManager.getConfigDir()))
        } finally {
            lock.unlock()
        }
    }

    fun queue(context: SyncStore.Context, plan: SyncPlan.Resolved) = withAvailableStore { store ->
        store.verifyBaseline(context, plan)
        pending = Pending(context, plan)
    }

    fun cancel() = lock.withLock { pending = null }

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
        // 在 263 中 appWillBeClosed 已完成最终保存，ShutDownTracker 在容器释放后才执行。
        ShutDownTracker.getInstance().registerShutdownTask {
            try {
                store.applyOnExit(operation.context, operation.plan, state)
            } catch (error: Exception) {
                logger.warn("Could not apply WebDAV settings during IDE shutdown", error)
            }
        }
    }

    companion object {
        fun instance(): SyncApplication = ApplicationManager.getApplication().getService(SyncApplication::class.java)
    }
}

class SyncExitListener : AppLifecycleListener {
    override fun appWillBeClosed(isRestart: Boolean) {
        ApplicationManager.getApplication().getServiceIfCreated(SyncApplication::class.java)?.scheduleAfterSave()
    }
}

internal object IdeSchemeState {
    fun names(scope: Set<SyncCategory>): Map<SyncCategory, String> = buildMap {
        if (SyncCategory.KEYMAPS in scope) put(SyncCategory.KEYMAPS, KeymapManagerEx.getInstanceEx().activeKeymap.name)
        if (SyncCategory.COLORS in scope) put(SyncCategory.COLORS, EditorColorsManager.getInstance().globalScheme.name)
    }

    fun capture(scope: Set<SyncCategory>): Map<SyncCategory, ActiveSchemeSettings.State> = buildMap {
        if (SyncCategory.KEYMAPS in scope) {
            val keymaps = KeymapManagerEx.getInstanceEx()
            put(SyncCategory.KEYMAPS, option(keymaps, keymaps.activeKeymap.name, keymaps.allKeymaps.map { it.name }.toSet()))
        }
        if (SyncCategory.COLORS in scope) {
            val colors = EditorColorsManager.getInstance() as EditorColorsManagerImpl
            put(SyncCategory.COLORS, option(colors, colors.globalScheme.name, colors.schemeManager.allSchemeNames.toSet()))
        }
    }

    private fun option(manager: Any, current: String, available: Set<String>): ActiveSchemeSettings.State {
        val storage = manager.javaClass.getAnnotation(State::class.java)?.storages?.single()
            ?: throw IOException("Unexpected storage for active scheme")
        val componentStore = ApplicationManager.getApplication().getService(IComponentStore::class.java)
        // 263 的组件存储优先读取 PER_OS 路径，注解原值只用于读取历史通用设置。
        val spec = if (storage.roamingType == RoamingType.PER_OS) getOsDependentStorage(storage.value) else storage.value
        val file = componentStore.storageManager.expandMacro(spec)
        return ActiveSchemeSettings.State(file, current, available)
    }
}
