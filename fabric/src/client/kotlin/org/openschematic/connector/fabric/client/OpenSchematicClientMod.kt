package org.openschematic.connector.fabric.client

import com.mojang.blaze3d.platform.InputConstants
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.minecraft.client.KeyMapping
import org.openschematic.connector.core.ipc.UiSurface
import org.openschematic.connector.fabric.client.command.ClientCommands
import org.openschematic.connector.fabric.client.compat.ClientCompat
import org.openschematic.connector.fabric.client.ipc.ClientIpc
import org.openschematic.connector.fabric.client.services.ConnectorClientServices
import org.openschematic.connector.fabric.client.ui.OpenSchematicPanels
import org.slf4j.LoggerFactory

class OpenSchematicClientMod : ClientModInitializer {

    companion object {
        private val LOGGER = LoggerFactory.getLogger("openschematic-client")
        val services: ConnectorClientServices by lazy { ConnectorClientServices() }
    }

    private lateinit var browseKey: KeyMapping
    private lateinit var uploadKey: KeyMapping
    private lateinit var accountKey: KeyMapping
    private lateinit var toggleDocksKey: KeyMapping

    override fun onInitializeClient() {
        services.init()

        browseKey = ClientCompat.registerKeybind("key.openschematic_connector.browse")
        uploadKey = ClientCompat.registerKeybind("key.openschematic_connector.upload")
        accountKey = ClientCompat.registerKeybind("key.openschematic_connector.account")
        toggleDocksKey = ClientCompat.registerKeybind("key.openschematic_connector.toggle_docks", InputConstants.KEY_H)

        ClientIpc.init { openUi ->
            if (!services.config.allowServerOpenUi) return@init
            services.runOnClient {
                when (openUi.surface) {
                    UiSurface.BROWSE -> OpenSchematicPanels.openBrowse()
                    UiSurface.DETAIL -> if (openUi.contextId.isNotBlank()) OpenSchematicPanels.openDetail(openUi.contextId)
                    UiSurface.UPLOAD -> OpenSchematicPanels.openUpload()
                    UiSurface.ACCOUNT -> OpenSchematicPanels.openAccount()
                }
            }
        }

        ClientCommandRegistrationCallback.EVENT.register { dispatcher, _ ->
            ClientCommands.register(dispatcher)
        }

        ClientTickEvents.END_CLIENT_TICK.register {
            services.previews.tick()
            services.flowPreview.tick()
            ClientIpc.tick()
            while (browseKey.consumeClick()) OpenSchematicPanels.openBrowse()
            while (uploadKey.consumeClick()) OpenSchematicPanels.openUpload()
            while (accountKey.consumeClick()) OpenSchematicPanels.openAccount()
            while (toggleDocksKey.consumeClick()) OpenSchematicPanels.toggleHideDocks()
        }

        ClientLifecycleEvents.CLIENT_STOPPING.register {
            OpenSchematicPanels.shutdownScripts()
            services.flowPreview.shutdown()
            services.shutdown()
        }

        LOGGER.info(
            "OpenSchematic Connector client initialized (API: {}, Litematica: {})",
            services.config.baseUrl,
            if (services.litematica != null) "detected" else "not installed",
        )
    }
}
