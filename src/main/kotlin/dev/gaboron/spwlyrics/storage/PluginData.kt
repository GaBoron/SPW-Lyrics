package dev.gaboron.spwlyrics.storage

import com.sun.jna.platform.win32.KnownFolders
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.WinError
import com.sun.jna.ptr.PointerByReference
import java.nio.file.Path

internal object PluginData {
    val root: Path by lazy {
        val fallback = Path.of(System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)
            ?: System.getProperty("user.home"))
        resolve(fallback, System.getProperty("os.name").startsWith("Windows")) {
            WindowsLocalData.physicalPath()
        }
    }

    fun resolve(fallback: Path, windows: Boolean, localData: () -> Path): Path {
        // Older hosts may lack the native bridge. Keep their existing storage accessible.
        val physical = if (windows) runCatching(localData).getOrNull() else null
        return (physical?.takeIf { it.isAbsolute } ?: fallback).resolve("SPW Lyrics")
    }
}

internal object WindowsLocalData {
    // Explorer and external tools cannot see the packaged process's virtual AppData view.
    private const val RETURN_FILTER_REDIRECTION_TARGET = 0x00040000
    private const val DONT_VERIFY = 0x00004000

    fun physicalPath(): Path {
        val com = Ole32.INSTANCE
        val status = com.CoInitializeEx(null, Ole32.COINIT_MULTITHREADED).toInt()
        check(status >= 0 || status == WinError.RPC_E_CHANGED_MODE)
        val output = PointerByReference()
        try {
            val result = Shell32.INSTANCE.SHGetKnownFolderPath(
                KnownFolders.FOLDERID_LocalAppData,
                RETURN_FILTER_REDIRECTION_TARGET or DONT_VERIFY,
                null,
                output,
            )
            check(result.toInt() >= 0)
            return Path.of(output.value.getWideString(0))
        } finally {
            output.value?.let(com::CoTaskMemFree)
            if (status >= 0) com.CoUninitialize()
        }
    }
}
