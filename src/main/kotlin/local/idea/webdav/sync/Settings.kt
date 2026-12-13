package local.idea.webdav.sync

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import java.util.EnumSet

@Service(Service.Level.APP)
@State(
    name = "PersonalWebDavSyncSettings",
    storages = [Storage("personal-webdav-sync.xml", roamingType = RoamingType.DISABLED)]
)
class Settings : SimplePersistentStateComponent<Settings.State>(State()) {
    class State : BaseState() {
        var url by string("")
        var username by string("")
        var language by string("zh")
        var categories by string(SyncCategory.serialize(EnumSet.allOf(SyncCategory::class.java)))
    }

    private fun credentialAttributes(): CredentialAttributes =
        CredentialAttributes(generateServiceName("PersonalWebDavSync", "webdav"))

    /** Must be called off the EDT because PasswordSafe performs blocking credential store I/O. */
    fun loadPassword(): String =
        PasswordSafe.instance.getPassword(credentialAttributes()).orEmpty()

    /** Must be called off the EDT because PasswordSafe performs blocking credential store I/O. */
    fun savePassword(username: String, password: String) {
        PasswordSafe.instance.set(credentialAttributes(), Credentials(username, password))
    }

    companion object {
        fun instance(): Settings =
            ApplicationManager.getApplication().getService(Settings::class.java)

        fun exportPluginList(): String = PluginManagerCore.plugins
            .filter { !it.isBundled }
            .sortedBy { it.pluginId.idString }
            .joinToString("\n") {
                val status = if (PluginManagerCore.isDisabled(it.pluginId)) "disabled" else "enabled"
                "${it.pluginId.idString}\t${it.name}\t${it.version}\t$status"
            }
            .let { if (it.isEmpty()) "(none)\n" else "$it\n" }
    }
}
