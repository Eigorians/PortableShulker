package com.eastcompany.eastsub.portableShulker

import org.bukkit.plugin.java.JavaPlugin

class PortableShulker : JavaPlugin() {

    private lateinit var manager: ShulkerManager

    override fun onEnable() {
        manager = ShulkerManager(this)
        server.pluginManager.registerEvents(ShulkerListener(manager), this)
    }

    override fun onDisable() {
        if (::manager.isInitialized) manager.finishAll()
    }
}
