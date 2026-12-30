package io.github.wkbin.pocketlx

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LxLoaderRuntimeInstrumentedTest {

    private lateinit var rootfsManager: RootfsManager
    private lateinit var session: PocketLxSession

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        rootfsManager = RootfsManager(ctx)
        if (!rootfsManager.isInstalled()) {
            try {
                rootfsManager.installAlpine { _, _ -> }
            } catch (_: Throwable) {
                // Skip if device has no network and rootfs was not pre-installed
            }
        }
        assumeTrue("Alpine rootfs must be installed on device", rootfsManager.isInstalled())
        session = PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfsManager.rootfsDir.absolutePath
        )
    }

    @Test
    fun m1BaselineSevenChecksPassWithoutRegression() {
        val checks = listOf(
            Triple("T1_ID", "id", "uid=0(root) gid=0(root)"),
            Triple("T2_OS_RELEASE", "cat /etc/os-release", "3.21"),
            Triple("T3_PWD_LS", "pwd && ls /", "bin"),
            Triple("T4_PIPE_FORK", "/bin/sh -c 'ls /bin | wc -l'", ""),
            Triple(
                "T5_SHEBANG",
                "printf '#!/bin/sh\\necho POCKETLX_OK\\n' > /tmp/test_m2_shebang.sh && chmod +x /tmp/test_m2_shebang.sh && /tmp/test_m2_shebang.sh && rm -f /tmp/test_m2_shebang.sh",
                "POCKETLX_OK"
            ),
            Triple(
                "T6_SYMLINK_PROC",
                "readlink /etc/os-release && ls -d /proc/self /dev/null /dev/shm",
                "os-release"
            ),
            Triple(
                "T7_BENCH_5000",
                "i=0; while [ \$i -lt 5000 ]; do test -e /etc/os-release; i=\$((i+1)); done; echo DONE_5000",
                "DONE_5000"
            )
        )

        for ((name, cmd, expect) in checks) {
            val (code, rawOut) = session.runCommandBlocking(cmd)
            val clean = rawOut.trim()
            assertEquals("$name failed with exit=$code output=$clean", 0, code)
            if (expect.isNotEmpty()) {
                assertTrue("$name expected '$expect' in '$clean'", clean.contains(expect))
            }
            if (name == "T4_PIPE_FORK") {
                val count = clean.toIntOrNull() ?: 0
                assertTrue("T4_PIPE_FORK expected positive bin count, got '$clean'", count > 0)
            }
        }
    }

    @Test
    fun m2ProcSelfExeThreadSelfExeAndFchownatEnoentWork() {
        val (exeCode, exeOut) = session.runCommandBlocking(
            """
            SELF_EXE=$(readlink /proc/self/exe)
            THREAD_EXE=$(readlink /proc/thread-self/exe)
            echo "SELF=${'$'}SELF_EXE"
            echo "THREAD=${'$'}THREAD_EXE"
            test -n "${'$'}SELF_EXE" && test "${'$'}SELF_EXE" = "${'$'}THREAD_EXE" && echo EXE_MATCH
            """.trimIndent()
        )
        assertEquals("readlink /proc/self/exe failed: $exeOut", 0, exeCode)
        assertTrue("Expected EXE_MATCH in: $exeOut", exeOut.contains("EXE_MATCH"))
        assertFalse("Guest /proc/self/exe must not leak host /data path: $exeOut", exeOut.contains("/data/user/"))

        val (chownCode, chownOut) = session.runCommandBlocking(
            """
            rm -f /tmp/m2_missing_chown /tmp/m2_existing_chown
            chown 0:0 /tmp/m2_missing_chown 2>&1
            MISS_RC=$?
            touch /tmp/m2_existing_chown
            chown 0:0 /tmp/m2_existing_chown
            OK_RC=$?
            rm -f /tmp/m2_existing_chown
            echo "MISS_RC=${'$'}MISS_RC OK_RC=${'$'}OK_RC"
            """.trimIndent()
        )
        assertEquals("chown test script failed: $chownOut", 0, chownCode)
        assertTrue("Expected non-zero chown on missing path in: $chownOut", !chownOut.contains("MISS_RC=0 "))
        assertTrue("Expected No such file in: $chownOut", chownOut.contains("No such file"))
        assertTrue("Expected OK_RC=0 on existing path in: $chownOut", chownOut.contains("OK_RC=0"))

        val (escapeCode, escapeOut) = session.runCommandBlocking("cat /dev/../etc/os-release")
        assertEquals("cat /dev/../etc/os-release failed: $escapeOut", 0, escapeCode)
        assertTrue("Expected Alpine 3.21 via /dev/../etc escape: $escapeOut", escapeOut.contains("3.21"))

        // Guard Chromium child spawn path: execve("/proc/self/exe", ...) must re-exec the guest binary.
        // Alpine's /bin/sh is BusyBox, which selects applets from basename(argv[0]); link /tmp/echo -> /proc/self/exe.
        val (selfExecCode, selfExecOut) = session.runCommandBlocking(
            "/bin/sh -c 'ln -sf /proc/self/exe /tmp/echo && /tmp/echo SELF_EXEC_OK && rm -f /tmp/echo'"
        )
        assertEquals("execve /proc/self/exe failed (exit=$selfExecCode): $selfExecOut", 0, selfExecCode)
        assertTrue("Expected SELF_EXEC_OK in: $selfExecOut", selfExecOut.contains("SELF_EXEC_OK"))
    }

    @Test
    fun m2DevShmFlockInotifySysvShmAndForkScratchReclaimWork() {
        val (code, out) = session.runCommandBlocking(
            """
            set -e
            # 1. /dev/shm + flock
            echo "SHM_PAYLOAD" > /dev/shm/m2_flock_test
            flock -x /dev/shm/m2_flock_test -c 'cat /dev/shm/m2_flock_test'
            rm -f /dev/shm/m2_flock_test

            # 2. inotify_add_watch via busybox inotifyd
            rm -rf /tmp/m2_inotify_dir /tmp/m2_inotify_log
            mkdir -p /tmp/m2_inotify_dir
            printf '#!/bin/sh\necho "INOTIFY_EVENT:${'$'}1:${'$'}2:${'$'}3" >> /tmp/m2_inotify_log\n' > /tmp/m2_inotify_cb.sh
            chmod +x /tmp/m2_inotify_cb.sh
            /sbin/inotifyd /tmp/m2_inotify_cb.sh /tmp/m2_inotify_dir:w &
            IPID=$!
            usleep 100000
            echo "hello" > /tmp/m2_inotify_dir/trigger.txt
            usleep 150000
            kill "${'$'}IPID" 2>/dev/null || true
            wait "${'$'}IPID" 2>/dev/null || true
            cat /tmp/m2_inotify_log
            rm -rf /tmp/m2_inotify_dir /tmp/m2_inotify_cb.sh /tmp/m2_inotify_log

            # 3. SysV SHM syscall trapping sanity (ipcrm -m on non-existent id returns EINVAL cleanly, no SIGSYS crash)
            set +e
            SHM_OUT=$(ipcrm -m 999999 2>&1)
            SHM_RC=$?
            set -e
            if [ "${'$'}SHM_RC" -gt 0 ] && [ "${'$'}SHM_RC" -lt 128 ]; then
                echo "SYSV_SHM_TRAPPED:${'$'}SHM_RC:${'$'}SHM_OUT"
            fi

            # 4. >64 forked children under lxloader verifying SIGSYS scratch arena + fork reclaim
            i=0
            while [ "${'$'}i" -lt 72 ]; do
                ( test -e /etc/os-release && readlink /etc/os-release > /dev/null ) &
                i=$((i + 1))
            done
            wait
            echo "FORK_RECLAIM_72_OK"

            # 5. Nested command execution / subshell (guards against clone3 CLONE_CLEAR_SIGHAND)
            SUB_OUT=$(/bin/sh -c '/bin/sh -c "id -u"')
            test "${'$'}SUB_OUT" = "0" && echo "NESTED_SPAWN_OK"
            """.trimIndent()
        )
        assertEquals("M2 runtime checks failed (exit=$code): $out", 0, code)
        assertTrue("Expected SHM_PAYLOAD in: $out", out.contains("SHM_PAYLOAD"))
        assertTrue("Expected INOTIFY_EVENT in: $out", out.contains("INOTIFY_EVENT:"))
        assertTrue("Expected trigger.txt in inotify event: $out", out.contains("trigger.txt"))
        assertTrue("Expected SYSV_SHM_TRAPPED in: $out", out.contains("SYSV_SHM_TRAPPED"))
        assertTrue("Expected FORK_RECLAIM_72_OK in: $out", out.contains("FORK_RECLAIM_72_OK"))
        assertTrue("Expected NESTED_SPAWN_OK in: $out", out.contains("NESTED_SPAWN_OK"))
    }

    @Test
    fun linkatFollowSymlinkCreatesRegularFileNotDanglingSymlink() {
        assumeTrue("Ubuntu rootfs with python3 required", rootfsManager.isUbuntuInstalled())
        val ubuntuSession = PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfsManager.ubuntuRootfsDir.absolutePath
        )
        val script = """
            import ctypes, os, stat
            dest = '/tmp/pocketlx_linkat_follow_test'
            if os.path.lexists(dest):
                os.unlink(dest)
            o_tmpfile = getattr(os, 'O_TMPFILE', 0o20200000)
            try:
                fd = os.open('/tmp', o_tmpfile | os.O_RDWR, 0o600)
            except OSError:
                tmp_path = dest + '.src'
                fd = os.open(tmp_path, os.O_CREAT | os.O_RDWR | os.O_TRUNC, 0o600)
                os.unlink(tmp_path)
            try:
                payload = b'LINKAT_FOLLOW_OK'
                os.write(fd, payload)
                libc = ctypes.CDLL(None, use_errno=True)
                rc = libc.linkat(-100, f'/proc/self/fd/{fd}'.encode(), -100, dest.encode(), 0x400)
                if rc != 0:
                    err = ctypes.get_errno()
                    raise RuntimeError(f'linkat failed rc={rc} errno={err} ({os.strerror(err)})')
            finally:
                os.close(fd)
            st = os.lstat(dest)
            assert stat.S_ISREG(st.st_mode), f'expected regular file, mode={oct(st.st_mode)}'
            assert not stat.S_ISLNK(st.st_mode), 'must not create a symlink'
            with open(dest, 'rb') as f:
                data = f.read()
            os.unlink(dest)
            assert data == b'LINKAT_FOLLOW_OK', f'unexpected content: {data!r}'
            print('LINKAT_FOLLOW_REGULAR_OK')
        """.trimIndent()
        val (code, out) = ubuntuSession.runCommandBlocking(
            "python3 -c ${"'" + script.replace("'", "'\"'\"'") + "'"}"
        )
        assertEquals("linkat(AT_SYMLINK_FOLLOW) failed (exit=$code): $out", 0, code)
        assertTrue("Expected LINKAT_FOLLOW_REGULAR_OK in: $out", out.contains("LINKAT_FOLLOW_REGULAR_OK"))
    }
}
