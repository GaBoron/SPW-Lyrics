package dev.gaboron.spwlyrics.integration

object SpwLyricsActions {
    @JvmStatic
    fun openWorkspace() = PluginRuntime.openWorkspace()

    @JvmStatic
    fun openManualSearch() = PluginRuntime.openManualSearch()

    @JvmStatic
    fun openBatchProcessing() = PluginRuntime.openBatchProcessing()

    @JvmStatic
    fun openMetadataEditor() = PluginRuntime.openMetadataEditor()

    @JvmStatic
    fun openCacheFolder() = PluginRuntime.openCacheFolder()

    @JvmStatic
    fun exportLogs() = PluginRuntime.exportLogs()

    @JvmStatic
    fun openSponsor() = PluginRuntime.openSponsor()

    @JvmStatic
    fun resetTutorials() = PluginRuntime.resetTutorials()

    @JvmStatic
    fun openPrivacy() = dev.gaboron.spwlyrics.telemetry.PrivacySettings.show()

    @JvmStatic
    fun openLocalApiSettings() = dev.gaboron.spwlyrics.localapi.LocalApiSettings.show()
}
