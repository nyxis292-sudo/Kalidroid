package com.kalidroid.app

import android.content.Context
import android.os.Build
import android.os.Environment
import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream

class KaliEnv(private val context: Context) {
    val homeDir: File = File(context.filesDir, "kalidroid")
    val rootDir: File = File(homeDir, "kali-arm64")
    val stateDir: File = File(homeDir, "state")
    val procDir: File = File(homeDir, "proc_binds")
    val shmDir: File = File(homeDir, "shm")
    val emptyDir: File = File(homeDir, "empty")
    val tmpDir: File = File(homeDir, "tmp")
    val logDir: File = File(homeDir, "logs")
    val nativeDir: String = context.applicationInfo.nativeLibraryDir

    val prootBin: String get() = "$nativeDir/libproot.so"
    val prootLoader: String get() = "$nativeDir/libproot_loader.so"
    val prootLoader32: String get() = "$nativeDir/libproot_loader32.so"

    fun isInstalled(): Boolean {
        return File(rootDir, ".kalidroid_extracted").exists() && File(rootDir, "etc").isDirectory
    }

    private fun guestPathExists(relPath: String): Boolean {
        val f = File(rootDir, relPath)
        return f.exists() || runCatching { Os.lstat(f.absolutePath) }.isSuccess
    }

    fun hasDesktopPackages(): Boolean {
        return (guestPathExists("usr/bin/tigervncserver") || guestPathExists("usr/bin/vncserver")) &&
            guestPathExists("usr/bin/startxfce4") &&
            guestPathExists("usr/share/themes/Kali-Dark") &&
            File(rootDir, "usr/share/novnc/vnc.html").exists() &&
            (guestPathExists("usr/bin/firefox-esr") || guestPathExists("usr/bin/firefox")) &&
            guestPathExists("usr/bin/fastfetch") &&
            guestPathExists("usr/bin/gdebi-gtk") &&
            (guestPathExists("usr/bin/synaptic") || guestPathExists("usr/sbin/synaptic")) &&
            File(rootDir, "var/lib/kalidroid/base_tools_v3.done").exists()
    }

    fun ensureRuntimeDirs() {
        listOf(homeDir, stateDir, procDir, shmDir, emptyDir, tmpDir, logDir).forEach { it.mkdirs() }
        File(rootDir, "tmp").mkdirs()
        File(rootDir, "dev/shm").mkdirs()
        File(rootDir, "root").mkdirs()

        runCatching { android.system.Os.chmod(File(rootDir, "tmp").absolutePath, 0x3FF) }
        runCatching { android.system.Os.chmod(shmDir.absolutePath, 0x3FF) }

        writeProcFallback("stat", """
            cpu  1000 0 500 80000 100 0 50 0 0 0
            cpu0 250 0 125 20000 25 0 12 0 0 0
            cpu1 250 0 125 20000 25 0 12 0 0 0
            cpu2 250 0 125 20000 25 0 13 0 0 0
            cpu3 250 0 125 20000 25 0 13 0 0 0
            intr 100000
            ctxt 200000
            btime 1700000000
            processes 5000
            procs_running 1
            procs_blocked 0
        """.trimIndent() + "\n")

        writeProcFallback("uptime", "3600.00 14000.00\n")
        writeProcFallback("loadavg", "0.15 0.10 0.05 1/120 1000\n")
        writeProcFallback(
            "version",
            "Linux version ${System.getProperty("os.version") ?: "5.15.0"} (kalidroid@android) #1 SMP PREEMPT\n"
        )
        writeProcFallback("vmstat", """
            nr_free_pages 200000
            nr_inactive_anon 50000
            nr_active_anon 80000
            nr_inactive_file 100000
            nr_active_file 60000
        """.trimIndent() + "\n")
    }

    private fun writeProcFallback(name: String, content: String) {
        val sysFile = File("/proc/$name")
        if (!sysFile.canRead()) {
            File(procDir, name).writeText(content)
        }
    }

    fun hostEnv(forceNoSeccomp: Boolean? = null): Array<String> {
        val noSeccomp = forceNoSeccomp
            ?: (Build.VERSION.SDK_INT >= 34 || File(stateDir, "proot_no_seccomp").exists())
        val list = mutableListOf(
            "PATH=/system/bin:/system/xbin",
            "LD_LIBRARY_PATH=$nativeDir",
            "PROOT_LOADER=$prootLoader",
            "PROOT_LOADER_32=$prootLoader32",
            "PROOT_TMP_DIR=${tmpDir.absolutePath}",
            "TMPDIR=${tmpDir.absolutePath}",
            "HOME=${homeDir.absolutePath}",
            "TERM=xterm-256color"
        )
        if (noSeccomp) {
            list.add("PROOT_NO_SECCOMP=1")
        }
        return list.toTypedArray()
    }

    fun buildProotShellArgs(guestCommand: List<String>? = null): Array<String> {
        ensureRuntimeDirs()
        val args = mutableListOf(
            prootBin,
            "--link2symlink",
            "-0",
            "-r", rootDir.absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${emptyDir.absolutePath}:/sys/fs/selinux",
            "-b", "/dev/urandom:/dev/random",
            "-b", "${shmDir.absolutePath}:/dev/shm",
            "-w", "/root"
        )

        for (pfile in listOf("stat", "uptime", "loadavg", "version", "vmstat")) {
            val hostFile = File("/proc/$pfile")
            val bindFile = File(procDir, pfile)
            if (!hostFile.canRead() && bindFile.exists()) {
                args.add("-b")
                args.add("${bindFile.absolutePath}:/proc/$pfile")
            }
        }

        val sdcard = Environment.getExternalStorageDirectory()
        if (sdcard != null && sdcard.exists() && sdcard.canRead()) {
            args.add("-b")
            args.add("${sdcard.absolutePath}:/sdcard")
        }

        args.addAll(
            listOf(
                "/usr/bin/env", "-i",
                "HOME=/root",
                "USER=root",
                "TERM=xterm-256color",
                "LANG=C.UTF-8",
                "LC_ALL=C.UTF-8",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            )
        )

        if (guestCommand != null && guestCommand.isNotEmpty()) {
            args.addAll(guestCommand)
        } else {
            val shell = if (File(rootDir, "usr/bin/zsh").exists()) "/usr/bin/zsh" else "/bin/bash"
            args.add(shell)
            args.add("-l")
        }
        return args.toTypedArray()
    }

    fun configureGuestDefaults() {
        ensureRuntimeDirs()
        val etcDir = File(rootDir, "etc")
        etcDir.mkdirs()

        val resolv = File(etcDir, "resolv.conf")
        if (resolv.exists()) resolv.delete()
        resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")

        val hosts = File(etcDir, "hosts")
        if (!hosts.exists() || !hosts.readText().contains("localhost")) {
            hosts.writeText("127.0.0.1 localhost kali\n::1 localhost ip6-localhost ip6-loopback\n")
        }

        val aptConfDir = File(etcDir, "apt/apt.conf.d")
        aptConfDir.mkdirs()
        File(aptConfDir, "99kalidroid-proot").writeText("APT::Sandbox::User \"root\";\n")
        File(aptConfDir, "99kalidroid-dpkg").writeText(
            """
            Dpkg::Options {
                "--force-confdef";
                "--force-confold";
            };
            """.trimIndent() + "\n"
        )

        val initramfsDir = File(etcDir, "initramfs-tools")
        initramfsDir.mkdirs()
        File(initramfsDir, "update-initramfs.conf").writeText("update_initramfs=no\nbackup_initramfs=no\n")

        val usrSbin = File(rootDir, "usr/sbin")
        usrSbin.mkdirs()
        val policyRc = File(usrSbin, "policy-rc.d")
        policyRc.writeText("#!/bin/sh\nexit 101\n")
        runCatching { Os.chmod(policyRc.absolutePath, 0x1ED) }

        val profileD = File(etcDir, "profile.d")
        profileD.mkdirs()
        File(profileD, "kalidroid-browser.sh").writeText(
            """
            export NO_AT_BRIDGE=1
            export GTK_A11Y=none
            export GVFS_DISABLE_FUSE=1
            export MOZ_FAKE_NO_SANDBOX=1
            export MOZ_DISABLE_CONTENT_SANDBOX=1
            export MOZ_DISABLE_GMP_SANDBOX=1
            export MOZ_DISABLE_RDD_SANDBOX=1
            export MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1
            export MOZ_DISABLE_UTILITY_SANDBOX=1
            export ELECTRON_DISABLE_SANDBOX=1
            export WINEPREFIX=/root/.wine
            export WINEDEBUG=-all
            """.trimIndent() + "\n"
        )

        val localBin = File(rootDir, "usr/local/bin")
        localBin.mkdirs()
        val bwrapWrapper = File(localBin, "bwrap")
        bwrapWrapper.writeText(
            """
            #!/bin/sh
            if [ ! -r /proc/sys/kernel/overflowuid ]; then
                echo "bwrap: No permissions to create a new namespace" >&2
                exit 1
            fi
            exec /usr/bin/bwrap "${'$'}@"
            """.trimIndent() + "\n"
        )
        runCatching { Os.chmod(bwrapWrapper.absolutePath, 0x1ED) }

        val browserWrapper = File(localBin, "kalidroid-browser")
        browserWrapper.writeText(
            """
            #!/bin/sh
            export HOME="${'$'}{HOME:-/root}"
            export DISPLAY="${'$'}{DISPLAY:-:1}"
            export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/tmp/runtime-root}"
            mkdir -p "${'$'}XDG_RUNTIME_DIR"
            chmod 700 "${'$'}XDG_RUNTIME_DIR" 2>/dev/null || true
            export MOZ_FAKE_NO_SANDBOX=1
            export MOZ_DISABLE_CONTENT_SANDBOX=1
            export MOZ_DISABLE_GMP_SANDBOX=1
            export MOZ_DISABLE_RDD_SANDBOX=1
            export MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1
            export MOZ_DISABLE_UTILITY_SANDBOX=1
            if [ -x /usr/bin/firefox-esr ]; then
                exec /usr/bin/firefox-esr "${'$'}@"
            elif [ -x /usr/bin/firefox ]; then
                exec /usr/bin/firefox "${'$'}@"
            elif [ -x /usr/bin/chromium ]; then
                exec /usr/bin/chromium --no-sandbox --disable-dev-shm-usage --disable-gpu "${'$'}@"
            else
                echo "No browser installed in Kalidroid" >&2
                exit 1
            fi
            """.trimIndent() + "\n"
        )
        runCatching { Os.chmod(browserWrapper.absolutePath, 0x1ED) }

        if (guestPathExists("usr/bin/firefox-esr")) {
            for (name in listOf("firefox-esr", "firefox")) {
                val f = File(localBin, name)
                f.writeText("#!/bin/sh\nexec /usr/local/bin/kalidroid-browser \"${'$'}@\"\n")
                runCatching { Os.chmod(f.absolutePath, 0x1ED) }
            }
        }

        val pkexecWrapper = File(localBin, "pkexec")
        pkexecWrapper.writeText(
            """
            #!/bin/sh
            if [ "${'$'}(id -u)" = "0" ]; then
                while [ "${'$'}#" -gt 0 ]; do
                    case "${'$'}1" in
                        --disable-internal-agent|--keep-cwd) shift ;;
                        --user) shift 2 ;;
                        --) shift; break ;;
                        -*) shift ;;
                        *) break ;;
                    esac
                done
                if [ "${'$'}#" -gt 0 ]; then
                    exec "${'$'}@"
                fi
            fi
            exec /usr/bin/pkexec "${'$'}@"
            """.trimIndent() + "\n"
        )
        runCatching { Os.chmod(pkexecWrapper.absolutePath, 0x1ED) }

        val synapticWrapper = File(localBin, "synaptic-pkexec")
        synapticWrapper.writeText(
            """
            #!/bin/sh
            if [ -x /usr/bin/synaptic ]; then
                exec /usr/bin/synaptic "${'$'}@"
            fi
            exec /usr/sbin/synaptic "${'$'}@"
            """.trimIndent() + "\n"
        )
        runCatching { Os.chmod(synapticWrapper.absolutePath, 0x1ED) }

        val vesktopWrapper = File(localBin, "vesktop")
        vesktopWrapper.writeText(
            """
            #!/bin/sh
            export HOME="${'$'}{HOME:-/root}"
            export DISPLAY="${'$'}{DISPLAY:-:1}"
            export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/tmp/runtime-root}"
            mkdir -p "${'$'}XDG_RUNTIME_DIR"
            chmod 700 "${'$'}XDG_RUNTIME_DIR" 2>/dev/null || true
            export ELECTRON_DISABLE_SANDBOX=1
            if [ -x /usr/bin/vesktop ]; then
                exec /usr/bin/vesktop --no-sandbox --disable-dev-shm-usage --disable-gpu "${'$'}@"
            elif [ -x /opt/Vesktop/vesktop ]; then
                exec /opt/Vesktop/vesktop --no-sandbox --disable-dev-shm-usage --disable-gpu "${'$'}@"
            else
                exec /usr/local/bin/kalidroid-browser "https://discord.com/app"
            fi
            """.trimIndent() + "\n"
        )
        runCatching { Os.chmod(vesktopWrapper.absolutePath, 0x1ED) }

        val exeRunner = File(localBin, "kalidroid-run-exe")
        exeRunner.writeText(
            """
            #!/bin/sh
            export HOME="${'$'}{HOME:-/root}"
            export DISPLAY="${'$'}{DISPLAY:-:1}"
            export WINEPREFIX="${'$'}{WINEPREFIX:-/root/.wine}"
            export WINEDEBUG="${'$'}{WINEDEBUG:--all}"
            TARGET="${'$'}1"
            if [ -z "${'$'}TARGET" ]; then
                echo "Usage: kalidroid-run-exe <file.exe|file.msi>" >&2
                exit 1
            fi
            if ! command -v wine >/dev/null 2>&1; then
                if command -v zenity >/dev/null 2>&1; then
                    zenity --info --title="Kalidroid" --text="Wine đang được cài đặt ở nền. Vui lòng đợi vài phút rồi mở lại tệp." 2>/dev/null || true
                fi
                exit 1
            fi
            if [ ! -f "${'$'}WINEPREFIX/.kalidroid_wow64_reg" ] && find /usr/lib -name 'libwow64fex.dll' 2>/dev/null | grep -q .; then
                mkdir -p "${'$'}WINEPREFIX"
                wineboot -u >/dev/null 2>&1 || true
                wine reg add 'HKLM\Software\Microsoft\Wow64\x86' /ve /t REG_SZ /d 'libwow64fex.dll' /f >/dev/null 2>&1 || true
                wine reg add 'HKLM\Software\Microsoft\Wow64\amd64' /ve /t REG_SZ /d 'wowbox64.dll' /f >/dev/null 2>&1 || true
                touch "${'$'}WINEPREFIX/.kalidroid_wow64_reg" 2>/dev/null || true
            fi
            case "${'$'}TARGET" in
                *.msi|*.MSI)
                    exec wine msiexec /i "${'$'}TARGET"
                    ;;
                *)
                    exec wine "${'$'}TARGET"
                    ;;
            esac
            """.trimIndent() + "\n"
        )
        runCatching { Os.chmod(exeRunner.absolutePath, 0x1ED) }
    }

    private fun normalizeArchivePath(rawName: String): String {
        var name = rawName.trimStart('.', '/')
        if (name == "kali-arm64") return ""
        if (name.startsWith("kali-arm64/")) {
            name = name.removePrefix("kali-arm64/")
        }
        return name.trimEnd('/')
    }

    fun extractEmbeddedRootfs(onProgress: (Int, String) -> Unit) {
        ensureRuntimeDirs()
        if (rootDir.exists()) {
            rootDir.deleteRecursively()
        }
        rootDir.mkdirs()

        val assetName = "kali-rootfs.tar.xz"
        val totalBytes = context.assets.openFd(assetName).use { it.length }.coerceAtLeast(1L)

        onProgress(2, "Đang giải nén Kali ARM64 rootfs...")

        val pendingHardlinks = mutableListOf<Pair<String, TarArchiveEntry>>()
        val pendingDirModes = mutableListOf<Pair<File, Int>>()
        var tarBytesRead = 0L
        var lastPct = 2
        val buffer = ByteArray(65536)

        val countingStream = object : java.io.FilterInputStream(
            BufferedInputStream(context.assets.open(assetName), 65536)
        ) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n > 0) {
                    tarBytesRead += n
                    val pct = (2 + ((tarBytesRead * 90) / totalBytes)).toInt().coerceIn(2, 92)
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress(pct, "Đang giải nén Kali ARM64 ($pct%)...")
                    }
                }
                return n
            }
        }

        XZInputStream(countingStream).use { xzIn ->
            TarArchiveInputStream(xzIn).use { tarIn ->
                while (true) {
                    val entry = tarIn.nextEntry ?: break
                    val rel = normalizeArchivePath(entry.name)
                    if (rel.isEmpty() || rel == "dev" || rel.startsWith("dev/")) continue
                    if (rel.contains("..")) continue

                    val outFile = File(rootDir, rel)
                    when {
                        entry.isDirectory -> {
                            outFile.mkdirs()
                            pendingDirModes.add(outFile to (entry.mode and 0xFFF))
                        }
                        entry.isSymbolicLink -> {
                            outFile.parentFile?.mkdirs()
                            if (outFile.exists() || runCatching { Os.lstat(outFile.absolutePath) }.isSuccess) {
                                outFile.delete()
                            }
                            runCatching { Os.symlink(entry.linkName, outFile.absolutePath) }
                        }
                        entry.isLink -> {
                            val targetRel = normalizeArchivePath(entry.linkName)
                            if (targetRel.isNotEmpty()) {
                                pendingHardlinks.add(targetRel to entry)
                            }
                        }
                        entry.isFile -> {
                            outFile.parentFile?.mkdirs()
                            if (outFile.exists() || runCatching { Os.lstat(outFile.absolutePath) }.isSuccess) {
                                outFile.delete()
                            }
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val n = tarIn.read(buffer)
                                    if (n < 0) break
                                    fos.write(buffer, 0, n)
                                }
                            }
                            runCatching { Os.chmod(outFile.absolutePath, entry.mode and 0xFFF) }
                        }
                    }
                }
            }
        }

        onProgress(93, "Đang liên kết tệp hệ thống...")
        for ((targetRel, entry) in pendingHardlinks) {
            val rel = normalizeArchivePath(entry.name)
            val linkFile = File(rootDir, rel)
            val targetFile = File(rootDir, targetRel)
            linkFile.parentFile?.mkdirs()
            if (linkFile.exists() || runCatching { Os.lstat(linkFile.absolutePath) }.isSuccess) {
                linkFile.delete()
            }
            if (targetFile.exists()) {
                runCatching {
                    targetFile.inputStream().use { inp ->
                        FileOutputStream(linkFile).use { out -> inp.copyTo(out) }
                    }
                    Os.chmod(linkFile.absolutePath, entry.mode and 0xFFF)
                }
            }
        }

        for ((dirFile, mode) in pendingDirModes.asReversed()) {
            runCatching { Os.chmod(dirFile.absolutePath, mode) }
        }

        if (!File(rootDir, "etc").isDirectory) {
            throw IllegalStateException("Giải nén thất bại: không tìm thấy /etc trong rootfs")
        }

        onProgress(96, "Đang cấu hình Kali Linux & proot...")
        configureGuestDefaults()
        verifyProot()
        File(rootDir, ".kalidroid_extracted").writeText("ok\n")
        onProgress(100, "Sẵn sàng!")
    }

    fun verifyProot() {
        ensureRuntimeDirs()
        val probeCmd = buildProotShellArgs(listOf("/bin/sh", "-c", "(/bin/sh -c 'echo KALIDROID_PROOT_OK')"))
        val preferNoSeccomp = Build.VERSION.SDK_INT >= 34
        val firstMode = preferNoSeccomp
        val secondMode = !preferNoSeccomp

        val (rc1, out1) = runProotProbe(probeCmd, forceNoSeccomp = firstMode)
        if (rc1 == 0 && out1.contains("KALIDROID_PROOT_OK")) {
            if (firstMode) {
                File(stateDir, "proot_no_seccomp").writeText("1\n")
            } else {
                File(stateDir, "proot_no_seccomp").delete()
            }
            return
        }
        val (rc2, out2) = runProotProbe(probeCmd, forceNoSeccomp = secondMode)
        if (rc2 == 0 && out2.contains("KALIDROID_PROOT_OK")) {
            if (secondMode) {
                File(stateDir, "proot_no_seccomp").writeText("1\n")
            } else {
                File(stateDir, "proot_no_seccomp").delete()
            }
            return
        }
        val diag = "proot=${File(prootBin).canExecute()}, loader=${File(prootLoader).canExecute()}"
        throw IllegalStateException("Kiểm tra proot thất bại (rc1=$rc1, rc2=$rc2, $diag): ${out2.ifBlank { out1 }}")
    }

    private fun runProotProbe(cmd: Array<String>, forceNoSeccomp: Boolean): Pair<Int, String> {
        return try {
            val pb = ProcessBuilder(*cmd)
            val envMap = pb.environment()
            envMap.clear()
            for (entry in hostEnv(forceNoSeccomp)) {
                val idx = entry.indexOf('=')
                if (idx > 0) envMap[entry.substring(0, idx)] = entry.substring(idx + 1)
            }
            pb.redirectErrorStream(true)
            val p = pb.start()
            val text = p.inputStream.bufferedReader().readText()
            val rc = p.waitFor()
            rc to text.trim()
        } catch (t: Throwable) {
            -1 to (t.message ?: t.javaClass.simpleName)
        }
    }
}
