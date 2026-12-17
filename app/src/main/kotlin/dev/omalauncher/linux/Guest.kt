package dev.omalauncher.linux

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.omalauncher.storage.LauncherData
import dev.omalauncher.storage.PhoneStorage
import dev.omalauncher.upgrade.Managed
import dev.omalauncher.upgrade.Policy
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.concurrent.thread

/** tawcroot runs the Linux guest inside [rootfs] (tawcroot/): rootless chroot, bind mounts and fake root in one process. */
class Guest(
    private val context: Context,
) {
    private val nativeDir = File(context.applicationInfo.nativeLibraryDir)
    val filesDir: File = context.filesDir
    val rootfs = File(filesDir, "arch")

    /** tawcroot keeps hardlink emulation state next to the rootfs, outside the guest view; Linux removal deletes it with the rootfs. */
    val store = File(filesDir, "tawcroot")
    val tmpDir = File(filesDir, "tmp")

    val runtimeDir = File(filesDir, "xdg")
    val waylandSocket = File(runtimeDir, "wayland-0")
    val keymap = File(filesDir, "keymap.xkb")

    val home = File(rootfs, "root")
    val applications = File(home, ".local/share/applications")
    val launcherConfig = File(home, ".config/omalauncher")

    /** Android's app sandbox allows reading only /sys/devices/system/cpu; a listable stand-in stops tools like btop aborting on the directories above it. */
    private val sysDir = File(filesDir, "sys")

    /** Android's app sandbox hides several /proc files from apps; tawcroot serves them from these updated stand-ins. */
    val procShim = ProcShim(File(filesDir, "proc"))

    @Volatile var graphicsEnv: List<String> = SOFTWARE_ENV

    @Volatile var stopped = false

    private val tawcroot = File(nativeDir, "libtawcroot.so")

    private val dataBinds =
        listOf(
            "$GUEST_HOME/.local/share/omarchy" to LauncherData.omarchyDir(context),
            "$GUEST_HOME/.config/omalauncher/widgets" to LauncherData.widgetsDir(context),
            "$GUEST_HOME/.config/omalauncher/style" to LauncherData.styleDir(context),
            "$GUEST_HOME/.config/omalauncher/home" to LauncherData.homeDir(context),
            "$GUEST_HOME/.config/omarchy/themes" to LauncherData.userThemesDir(context),
            "$GUEST_HOME/.config/omarchy/backgrounds" to LauncherData.userBackgroundsDir(context),
        )

    /** Android's Chinese, Japanese and Korean font, which the guest has none of (Arch's is ~300 MB). Absent on some devices; the guest then goes without, as before. */
    private val cjkFont = File("/system/fonts/NotoSansCJK-Regular.ttc")

    private val fontDir = File(filesDir, "fonts")
    private val fontLink = File(fontDir, cjkFont.name)

    private val fixedBinds = listOf("/tmp" to tmpDir, GUEST_RUNTIME_DIR to runtimeDir) + dataBinds

    private val storageBinds = if (PhoneStorage.supported()) listOf(PhoneStorage.GUEST to PhoneStorage.root) else emptyList()

    private val binds = fixedBinds + storageBinds

    private fun fontReady(): Boolean = cjkFont.isFile && fontLink.exists()

    /** Android's CJK font is the one file the guest sees from the fonts directory; the rootfs has only its empty stand-in. */
    fun hostFile(guestPath: String): File {
        if (guestPath == GUEST_CJK_FONT && cjkFont.isFile) return cjkFont
        for ((guest, host) in binds) {
            if (guestPath == guest || guestPath.startsWith("$guest/")) return File(host, guestPath.removePrefix(guest).removePrefix("/"))
        }
        return File(rootfs, guestPath.removePrefix("/"))
    }

    private val visible by lazy { (listOf(rootfs) + binds.map { it.second }).map { it.canonicalFile } }

    fun guestVisible(real: File) = visible.any { real.startsWith(it) }

    private val storageMount get() = File(rootfs, PhoneStorage.GUEST.removePrefix("/"))

    val guestFs by lazy { GuestFs(::hostFile, ::guestVisible) }

    /** Linux paths that a widget or Linux names resolve inside the guest: `..` stops at /, links follow inside the guest, and null means a loop or a path outside it. */
    fun guestFile(guestPath: String): File? = runCatching { guestFs.host(guestPath) }.getOrNull()

    fun guestPath(host: File): String? {
        for ((guest, dir) in binds) {
            if (host.startsWith(dir)) return (guest + "/" + host.relativeTo(dir).path).trimEnd('/')
        }
        return if (host.startsWith(rootfs)) "/" + host.relativeTo(rootfs).path else null
    }

    /** Linux setup calls this once, before any guest runs. */
    fun prepare() {
        discardTmp()
        LauncherData.deleteTree(runtimeDir)
        runtimeDir.mkdirs()
        for ((_, host) in dataBinds) host.mkdirs()
        for (sub in listOf("devices/system/cpu", "class", "block", "bus", "dev", "fs", "kernel")) File(sysDir, sub).mkdirs()
        procShim.binds
        ensureFont()
        if (rootfs.isDirectory) {
            storageMount.let { if (PhoneStorage.supported()) it.mkdirs() else it.delete() }
            File(rootfs, GUEST_CJK_FONT.removePrefix("/")).takeIf { it.isFile && it.length() == 0L }?.delete()
        }
        releasePacman()
        File(rootfs, "usr/bin/bwrap").takeIf { it.isFile && it.length() == 0L }?.delete()
        File(filesDir, "bwrap-shim").delete()
    }

    private fun ensureFont() {
        if (!fontDir.isDirectory) fontDir.mkdirs()
        if (!cjkFont.isFile) {
            fontLink.delete()
            return
        }
        runCatching {
            if (fontLink.exists()) {
                if (Files.isSymbolicLink(fontLink.toPath()) && Os.readlink(fontLink.path) == cjkFont.path) return
                fontLink.delete()
            }
            Files.createSymbolicLink(fontLink.toPath(), cjkFont.toPath())
        }.onFailure {
            Log.w("guest", "no CJK font bind", it)
            fontLink.delete()
        }
    }

    private fun releasePacman() {
        File(rootfs, "var/lib/pacman/db.lck").delete()
        Pacman.dropUnfinished(File(rootfs, "var/lib/pacman/local")).takeIf { it.isNotEmpty() }?.let { Log.w("guest", "unfinished pacman entries dropped: $it") }
    }

    fun stop() {
        stopped = true
        killAll()
        releasePacman()
    }

    private val discardedTmp = File(filesDir, "tmp-discarded")

    private fun discardTmp() {
        discardedTmp.mkdirs()
        if (tmpDir.exists() && !tmpDir.renameTo(File(discardedTmp, System.nanoTime().toString()))) LauncherData.deleteTree(tmpDir)
        tmpDir.mkdirs()
        thread(name = "tmp-discard", isDaemon = true) {
            runCatching { LauncherData.deleteTree(discardedTmp) }.onFailure { Log.w("guest", "old /tmp", it) }
        }
    }

    /** Android apps have no user namespaces, so the real bwrap fails; glycin and Codex look for this stand-in on PATH, where /usr/local/bin precedes the package's /usr/bin. */
    fun managed(): List<Managed> =
        listOf(Managed.asset(context, "bwrap-shim.sh", File(rootfs, "usr/local/bin/bwrap"), Policy.Owned, executable = true))

    private fun hostBinds(): List<Pair<String, File>> {
        tmpDir.mkdirs()
        runtimeDir.mkdirs()
        for ((_, host) in dataBinds) host.mkdirs()
        procShim.binds
        val out = ArrayList<Pair<String, File>>()
        out += PROC_SHIM_PATH to procShim.dir
        for ((guest, host) in listOf("/dev" to File("/dev"), "/proc" to File("/proc"), "/sys" to sysDir, "/sys/devices/system/cpu" to File("/sys/devices/system/cpu"))) {
            if (host.exists()) out += guest to host
        }
        if (fontReady()) out += GUEST_FONT_DIR to fontDir
        for ((guest, host) in binds) if (host.isDirectory) out += guest to host
        return out
    }

    private fun mountPoints(hostBinds: List<Pair<String, File>>) {
        if (!rootfs.isDirectory) return
        for ((guest, _) in hostBinds) {
            val mount = File(rootfs, guest.removePrefix("/"))
            if (!mount.exists()) mount.mkdirs()
        }
    }

    private fun command(hostBinds: List<Pair<String, File>>, script: String): List<String> =
        listOf(tawcroot.path, "-s", "-r", rootfs.path) +
            hostBinds.flatMap { (guest, host) ->
                val ro = if (guest == GUEST_FONT_DIR || guest == PROC_SHIM_PATH) ":ro" else ""
                listOf("-b", "${host.path}:$guest$ro")
            } +
            listOf(
                "--",
                "/usr/bin/env", "-i",
                "HOME=$GUEST_HOME",
                "USER=root",
                "LANG=C.UTF-8",
                "TZ=${java.util.TimeZone.getDefault().id}",
                "TERM=xterm-256color",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/bin:/usr/sbin:/root/.local/bin:/root/.local/share/mise/shims",
                "MISE_NPM_PACKAGE_MANAGER=npm",
                "DISABLE_AUTOUPDATER=1",
                "OPENCODE_DISABLE_AUTOUPDATE=1",
                "GROK_DISABLE_AUTOUPDATER=1",
                "BROWSER=xdg-open",
                "EDITOR=$EDIT_COMMAND",
                "VISUAL=$EDIT_COMMAND",
                "XDG_RUNTIME_DIR=$GUEST_RUNTIME_DIR",
                "DBUS_SESSION_BUS_ADDRESS=${SessionBus.ADDRESS}",
                "WAYLAND_DISPLAY=${waylandSocket.name}",
                "XDG_SESSION_TYPE=wayland",
                "GDK_BACKEND=wayland",
                "QT_QPA_PLATFORM=wayland",
                "MOZ_ENABLE_WAYLAND=1",
                "SDL_VIDEODRIVER=wayland",
            ) + graphicsEnv +
            listOf("/bin/sh", "-c", script)

    /** tawcroot re-execs libtawcroot.so for every guest process, so its own processes are the only /proc entries we can read and kill. */
    fun killAll() {
        for (dir in File("/proc").listFiles().orEmpty()) {
            val pid = dir.name.toIntOrNull() ?: continue
            val exe = runCatching { Os.readlink(File(dir, "exe").path) }.getOrNull()
            if (guestProcess(exe, tawcroot.path)) runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        }
    }

    private fun workingDirectory(): File {
        val path = home.toPath()
        return if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) home else rootfs
    }

    /** Linux guest `sh -c [script]`, stderr merged into stdout unless [mergeError] is false; needs [prepare] to have run and fails while Linux is [stopped]. [keepChildren] keeps background processes after the script exits, for app launchers like `code` that start the real program and exit. */
    fun start(
        script: String,
        keepChildren: Boolean = false,
        mergeError: Boolean = true,
    ): Process {
        if (stopped) throw IOException("Linux is stopped")
        val hostBinds = hostBinds()
        mountPoints(hostBinds)
        val builder = ProcessBuilder(command(hostBinds, script)).directory(workingDirectory()).redirectErrorStream(mergeError)
        builder.environment().clear()
        val process = builder.start()
        if (!keepChildren) watchSession(process)
        return process
    }

    private fun watchSession(process: Process) {
        val sid = pidOf(process) ?: return
        thread(name = "guest-session-$sid", isDaemon = true) {
            runCatching { process.waitFor() }
            killSession(sid)
        }
    }

    class PtyCommand(
        val argv: List<String>,
        val env: List<String>,
        val cwd: String,
    )

    /** tawcroot command for the built-in terminal, started as the terminal's session leader by the pty. */
    fun ptyCommand(script: String): PtyCommand {
        if (stopped) throw IOException("Linux is stopped")
        val hostBinds = hostBinds()
        mountPoints(hostBinds)
        val builder = ProcessBuilder(command(hostBinds, script)).directory(workingDirectory())
        builder.environment().clear()
        return PtyCommand(builder.command(), builder.environment().map { (name, value) -> "$name=$value" }, workingDirectory().path)
    }

    companion object {
        const val GUEST_HOME = "/root"

        const val GUEST_DOWNLOADS = "$GUEST_HOME/Downloads"

        const val GUEST_RUNTIME_DIR = "/run/user/0"

        private const val GUEST_CJK_FONT = "/usr/share/fonts/android/NotoSansCJK-Regular.ttc"

        private const val GUEST_FONT_DIR = "/usr/share/fonts/android"

        private const val PROC_SHIM_PATH = "/run/omalauncher-proc"
    }
}
