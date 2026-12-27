package app.pi.runtime

import androidx.annotation.Keep
import java.nio.ByteBuffer

/**
 * JNI bridge to Pi's self-contained POSIX PTY library (`libpipty.so`).
 *
 * Keeps native PTY allocation (`open("/dev/ptmx")`, `setsid`, `TIOCSCTTY`,
 * `TIOCSWINSZ`, `execve`, `poll`, `waitpid`) decoupled from the terminal UI
 * and free of any GPL-licensed runtime dependencies.
 */
@Keep
internal object PiPtyNative {
    init {
        System.loadLibrary("pipty")
    }

    @JvmStatic
    external fun createSubprocess(
        cmd: String,
        cwd: String,
        args: Array<String>,
        envVars: Array<String>,
        rows: Int,
        cols: Int,
        widthPx: Int,
        heightPx: Int,
        processId: IntArray,
    ): Int

    @JvmStatic
    external fun setPtyWindowSize(
        fd: Int,
        rows: Int,
        cols: Int,
        widthPx: Int,
        heightPx: Int,
    )

    @JvmStatic
    external fun waitForProcess(pid: Int): Int

    @JvmStatic
    external fun createPipe(): IntArray?

    @JvmStatic
    external fun readPty(
        ptmFd: Int,
        cancelFd: Int,
        directBuf: ByteBuffer,
        capacity: Int,
    ): Int

    @JvmStatic
    external fun writePty(
        ptmFd: Int,
        data: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    @JvmStatic
    external fun signalCancel(writeFd: Int)

    @JvmStatic
    external fun closeFd(fd: Int)
}
