package app.pi.ui.terminal

import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.MainThread
import app.pi.runtime.PiPtyNative
import app.pi.runtime.ProrootLaunchHandle
import app.pi.runtime.PtyLauncher
import io.github.sagernet.libghostty.GhosttyTerminalSession
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bridges a kernel PTY child process (spawned via `libpipty.so`) to a
 * [GhosttyTerminalSession].
 *
 * Concurrency & lifetime invariants:
 * - [spawn] MUST run on the permanent Android main thread so `tawcroot`'s
 *   `PR_SET_PDEATHSIG` binds to a thread that never exits during app lifetime
 *   (preventing 60-second worker-thread expiry from killing the guest).
 * - Master PTY fd ownership is reference-counted under [fdLock] so `close()`
 *   never races with an in-flight `readPty`, `writePty`, or `TIOCSWINSZ`.
 * - [sendInput] enqueues onto a dedicated daemon writer thread so large pastes
 *   never block the UI thread even when the PTY kernel buffer is full.
 * - On child exit, the waiter thread gives the reader up to 250 ms to flush
 *   final buffered output into Ghostty before delivering `session.finish(code)`.
 */
class PiPtyTransport private constructor(
    initialMasterFd: Int,
    val pid: Int,
    private val cancelReadFd: Int,
    initialCancelWriteFd: Int,
    private val session: GhosttyTerminalSession,
    private val prorootHandle: ProrootLaunchHandle?,
) : GhosttyTerminalSession.Transport {

    private val fdLock = Any()
    private var masterFd: Int = initialMasterFd
    private var fdClosed: Boolean = false
    private var activeFdUsers: Int = 0

    private val cancelLock = Any()
    private var cancelWriteFd: Int = initialCancelWriteFd

    private val closed = AtomicBoolean(false)
    private val processExited = AtomicBoolean(false)
    private val prorootDeleted = AtomicBoolean(false)

    private val writeQueue = LinkedBlockingQueue<ByteArray>()
    private lateinit var readerThread: Thread
    private lateinit var writerThread: Thread
    private lateinit var waiterThread: Thread

    private fun startThreads() {
        readerThread = Thread(::runReader, "pi-pty-read-$pid").apply {
            isDaemon = true
            start()
        }
        writerThread = Thread(::runWriter, "pi-pty-write-$pid").apply {
            isDaemon = true
            start()
        }
        waiterThread = Thread(::runWaiter, "pi-pty-wait-$pid").apply {
            isDaemon = true
            start()
        }
    }

    private inline fun <T> withMasterFd(block: (Int) -> T): T? {
        val fd = synchronized(fdLock) {
            if (fdClosed || masterFd < 0) return null
            activeFdUsers++
            masterFd
        }
        return try {
            block(fd)
        } finally {
            val toClose = synchronized(fdLock) {
                activeFdUsers--
                if (fdClosed && activeFdUsers == 0 && masterFd >= 0) {
                    val f = masterFd
                    masterFd = -1
                    f
                } else {
                    -1
                }
            }
            if (toClose >= 0) {
                PiPtyNative.closeFd(toClose)
            }
        }
    }

    private fun markMasterFdClosed() {
        val toClose = synchronized(fdLock) {
            fdClosed = true
            if (activeFdUsers == 0 && masterFd >= 0) {
                val f = masterFd
                masterFd = -1
                f
            } else {
                -1
            }
        }
        if (toClose >= 0) {
            PiPtyNative.closeFd(toClose)
        }
    }

    private fun signalCancelLocked() {
        synchronized(cancelLock) {
            if (cancelWriteFd >= 0) {
                PiPtyNative.signalCancel(cancelWriteFd)
            }
        }
    }

    private fun closeCancelWriteFdLocked() {
        val fd = synchronized(cancelLock) {
            val f = cancelWriteFd
            cancelWriteFd = -1
            f
        }
        if (fd >= 0) {
            PiPtyNative.closeFd(fd)
        }
    }

    private fun runReader() {
        val directBuf = ByteBuffer.allocateDirect(READ_BUFFER_BYTES)
        try {
            while (!closed.get()) {
                val n = withMasterFd { fd ->
                    PiPtyNative.readPty(fd, cancelReadFd, directBuf, directBuf.capacity())
                } ?: -2
                if (n > 0) {
                    directBuf.position(0)
                    directBuf.limit(n)
                    session.feedOutput(directBuf)
                } else {
                    break
                }
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                Log.w(TAG, "PTY reader stopped for pid=$pid", t)
            }
        } finally {
            closeCancelWriteFdLocked()
            PiPtyNative.closeFd(cancelReadFd)
            markMasterFdClosed()
        }
    }

    private fun runWriter() {
        try {
            while (!closed.get()) {
                val chunk = writeQueue.take()
                if (chunk === STOP_SENTINEL) break
                if (chunk.isEmpty()) continue
                val rc = withMasterFd { fd ->
                    PiPtyNative.writePty(fd, chunk, 0, chunk.size)
                } ?: break
                if (rc < 0) break
            }
        } catch (_: InterruptedException) {
            // Expected during close().
        } catch (t: Throwable) {
            if (!closed.get()) {
                Log.w(TAG, "PTY writer stopped for pid=$pid", t)
            }
        }
    }

    private fun runWaiter() {
        val exitCode = runCatching { PiPtyNative.waitForProcess(pid) }.getOrDefault(-1)
        processExited.set(true)
        // Let the kernel PTY master drain any trailing bytes written right before exit.
        runCatching { readerThread.join(EXIT_DRAIN_MS) }
        deleteProrootConfigOnce()
        session.finish(exitCode)
        closeInternal(reapProcessGroup = false)
    }

    private fun deleteProrootConfigOnce() {
        val handle = prorootHandle ?: return
        if (prorootDeleted.compareAndSet(false, true)) {
            runCatching { handle.deleteConfig() }
        }
    }

    override fun sendInput(data: ByteArray) {
        if (closed.get() || data.isEmpty()) return
        writeQueue.offer(data.copyOf())
    }

    override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {
        if (closed.get()) return
        withMasterFd { fd ->
            PiPtyNative.setPtyWindowSize(fd, rows, columns, widthPixels, heightPixels)
        }
    }

    override fun close() {
        closeInternal(reapProcessGroup = true)
    }

    private fun closeInternal(reapProcessGroup: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        writeQueue.offer(STOP_SENTINEL)
        if (::writerThread.isInitialized) {
            writerThread.interrupt()
        }
        signalCancelLocked()
        markMasterFdClosed()

        if (reapProcessGroup && pid > 0 && !processExited.get()) {
            // libpipty.so called setsid() before execve(), so `pid` is also the
            // process group id (pgid). Signal `-pid` so proot/proroot/tawcroot
            // and all nested children terminate cleanly without orphans.
            Thread({
                if (!processExited.get()) {
                    runCatching { Os.kill(-pid, OsConstants.SIGHUP) }
                }
                if (!processExited.get()) {
                    runCatching { Thread.sleep(120) }
                }
                if (!processExited.get()) {
                    runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
                }
                deleteProrootConfigOnce()
            }, "pi-term-reap-$pid").apply {
                isDaemon = true
                start()
            }
        } else {
            val handle = prorootHandle
            if (handle != null && !prorootDeleted.get()) {
                Thread({ deleteProrootConfigOnce() }, "pi-term-cfg-clean").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    companion object {
        private const val TAG = "PiPtyTransport"
        private const val READ_BUFFER_BYTES = 16 * 1024
        private const val EXIT_DRAIN_MS = 250L
        private val STOP_SENTINEL = ByteArray(0)

        @MainThread
        fun spawn(
            plan: PtyLauncher.DirectPtyPlan,
            session: GhosttyTerminalSession,
            prorootHandle: ProrootLaunchHandle?,
            initialCols: Int = 80,
            initialRows: Int = 24,
        ): PiPtyTransport {
            val cancelPipe = PiPtyNative.createPipe()
                ?: throw IllegalStateException("Failed to create PTY cancel pipe")
            val pidOut = IntArray(1)
            val masterFd = PiPtyNative.createSubprocess(
                cmd = plan.executablePath,
                cwd = plan.hostCwd,
                args = plan.argv,
                envVars = plan.env,
                rows = initialRows,
                cols = initialCols,
                widthPx = 0,
                heightPx = 0,
                processId = pidOut,
            )
            if (masterFd < 0 || pidOut[0] <= 0) {
                PiPtyNative.closeFd(cancelPipe[0])
                PiPtyNative.closeFd(cancelPipe[1])
                if (masterFd >= 0) PiPtyNative.closeFd(masterFd)
                throw IllegalStateException("Failed to spawn PTY subprocess: ${plan.executablePath}")
            }
            return PiPtyTransport(
                initialMasterFd = masterFd,
                pid = pidOut[0],
                cancelReadFd = cancelPipe[0],
                initialCancelWriteFd = cancelPipe[1],
                session = session,
                prorootHandle = prorootHandle,
            ).also { it.startThreads() }
        }
    }
}
