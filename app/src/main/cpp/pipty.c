/*
 * Copyright (c) 2026 heikeyangle-code. All Rights Reserved.
 *
 * Minimal, self-contained POSIX PTY bridge for Pi for Android.
 *
 * Responsibilities:
 *  - Allocate a kernel PTY pair via /dev/ptmx with UTF-8 line discipline (IUTF8).
 *  - Fork and exec a child in a fresh session (setsid + TIOCSCTTY) with exact
 *    argv/envp and clean inherited file descriptors, suitable for proot,
 *    proroot, tawcroot (without `-s`), and Termux bash.
 *  - Perform non-blocking cancellable reads via poll() directly into a direct
 *    ByteBuffer, blocking writes with EINTR/partial-write handling, window
 *    resizing (TIOCSWINSZ with pixel dimensions), and waitpid() reaping.
 */

#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static void free_string_array(char **arr) {
    if (!arr) return;
    for (size_t i = 0; arr[i] != NULL; i++) {
        free(arr[i]);
    }
    free(arr);
}

static char **copy_java_string_array(JNIEnv *env, jobjectArray jarr) {
    if (!jarr) return NULL;
    jsize count = (*env)->GetArrayLength(env, jarr);
    if (count < 0) return NULL;
    char **out = (char **)calloc((size_t)count + 1, sizeof(char *));
    if (!out) return NULL;
    for (jsize i = 0; i < count; i++) {
        jstring jstr = (jstring)(*env)->GetObjectArrayElement(env, jarr, i);
        if (!jstr) {
            out[i] = strdup("");
            if (!out[i]) {
                free_string_array(out);
                return NULL;
            }
            continue;
        }
        const char *utf = (*env)->GetStringUTFChars(env, jstr, NULL);
        if (!utf) {
            (*env)->DeleteLocalRef(env, jstr);
            free_string_array(out);
            return NULL;
        }
        out[i] = strdup(utf);
        (*env)->ReleaseStringUTFChars(env, jstr, utf);
        (*env)->DeleteLocalRef(env, jstr);
        if (!out[i]) {
            free_string_array(out);
            return NULL;
        }
    }
    out[count] = NULL;
    return out;
}

static char *copy_java_string(JNIEnv *env, jstring jstr) {
    if (!jstr) return NULL;
    const char *utf = (*env)->GetStringUTFChars(env, jstr, NULL);
    if (!utf) return NULL;
    char *dup = strdup(utf);
    (*env)->ReleaseStringUTFChars(env, jstr, utf);
    return dup;
}

static unsigned short clamp_ushort(jint value, unsigned short fallback) {
    if (value <= 0) return fallback;
    if (value > 65535) return 65535;
    return (unsigned short)value;
}

static int resolve_max_fd(void) {
    struct rlimit rl;
    long limit = 4096;
    if (getrlimit(RLIMIT_NOFILE, &rl) == 0 && rl.rlim_cur != RLIM_INFINITY) {
        limit = (long)rl.rlim_cur;
    } else {
        long sc = sysconf(_SC_OPEN_MAX);
        if (sc > 0) limit = sc;
    }
    if (limit < 1024) limit = 1024;
    if (limit > 65536) limit = 65536;
    return (int)limit;
}

static void reset_child_signals(void) {
    sigset_t empty;
    sigemptyset(&empty);
    sigprocmask(SIG_SETMASK, &empty, NULL);

    static const int sigs[] = {
        SIGHUP, SIGINT, SIGQUIT, SIGPIPE, SIGALRM, SIGTERM,
        SIGCHLD, SIGCONT, SIGTSTP, SIGTTIN, SIGTTOU, SIGUSR1, SIGUSR2
    };
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = SIG_DFL;
    sigemptyset(&sa.sa_mask);
    for (size_t i = 0; i < sizeof(sigs) / sizeof(sigs[0]); i++) {
        sigaction(sigs[i], &sa, NULL);
    }
}

JNIEXPORT jint JNICALL
Java_app_pi_runtime_PiPtyNative_createSubprocess(
    JNIEnv *env,
    jclass clazz,
    jstring jcmd,
    jstring jcwd,
    jobjectArray jargs,
    jobjectArray jenv,
    jint rows,
    jint cols,
    jint width_px,
    jint height_px,
    jintArray jpid_out
) {
    (void)clazz;
    if (!jcmd || !jpid_out || (*env)->GetArrayLength(env, jpid_out) < 1) {
        return -1;
    }

    char *cmd = copy_java_string(env, jcmd);
    char *cwd = copy_java_string(env, jcwd);
    char **argv = copy_java_string_array(env, jargs);
    char **envp = copy_java_string_array(env, jenv);

    if (!cmd || !cmd[0]) {
        free(cmd);
        free(cwd);
        free_string_array(argv);
        free_string_array(envp);
        return -1;
    }

    if (!argv || !argv[0]) {
        free_string_array(argv);
        argv = (char **)calloc(2, sizeof(char *));
        if (!argv) {
            free(cmd);
            free(cwd);
            free_string_array(envp);
            return -1;
        }
        argv[0] = strdup(cmd);
        if (!argv[0]) {
            free(cmd);
            free(cwd);
            free_string_array(argv);
            free_string_array(envp);
            return -1;
        }
    }

    if (!envp) {
        envp = (char **)calloc(1, sizeof(char *));
        if (!envp) {
            free(cmd);
            free(cwd);
            free_string_array(argv);
            return -1;
        }
    }

    int ptm = open("/dev/ptmx", O_RDWR | O_CLOEXEC);
    if (ptm < 0) {
        free(cmd);
        free(cwd);
        free_string_array(argv);
        free_string_array(envp);
        return -1;
    }

    char pts_name[256];
    memset(pts_name, 0, sizeof(pts_name));
    if (grantpt(ptm) != 0 || unlockpt(ptm) != 0 ||
        ptsname_r(ptm, pts_name, sizeof(pts_name)) != 0) {
        close(ptm);
        free(cmd);
        free(cwd);
        free_string_array(argv);
        free_string_array(envp);
        return -1;
    }

    struct termios tios;
    if (tcgetattr(ptm, &tios) == 0) {
        tios.c_iflag |= IUTF8;
        tios.c_iflag &= (tcflag_t)~(IXON | IXOFF);
        tcsetattr(ptm, TCSANOW, &tios);
    }

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = clamp_ushort(rows, 24);
    ws.ws_col = clamp_ushort(cols, 80);
    ws.ws_xpixel = clamp_ushort(width_px, 0);
    ws.ws_ypixel = clamp_ushort(height_px, 0);
    (void)ioctl(ptm, TIOCSWINSZ, &ws);

    int max_fd = resolve_max_fd();
    pid_t pid = fork();
    if (pid < 0) {
        close(ptm);
        free(cmd);
        free(cwd);
        free_string_array(argv);
        free_string_array(envp);
        return -1;
    }

    if (pid == 0) {
        /* Child process: async-signal-safe calls only. */
        reset_child_signals();

        if (setsid() < 0) {
            _exit(126);
        }

        int pts = open(pts_name, O_RDWR);
        if (pts < 0) {
            _exit(126);
        }

        (void)ioctl(pts, TIOCSCTTY, 0);
        (void)ioctl(pts, TIOCSWINSZ, &ws);

        if (dup2(pts, STDIN_FILENO) < 0 ||
            dup2(pts, STDOUT_FILENO) < 0 ||
            dup2(pts, STDERR_FILENO) < 0) {
            _exit(126);
        }

        if (pts > STDERR_FILENO) {
            close(pts);
        }
        if (ptm > STDERR_FILENO) {
            close(ptm);
        }
        for (int fd = 3; fd < max_fd; fd++) {
            close(fd);
        }

        if (cwd && cwd[0] != '\0') {
            (void)chdir(cwd);
        }

        execve(cmd, argv, envp);

        const char msg[] = "pipty: execve failed\n";
        (void)write(STDERR_FILENO, msg, sizeof(msg) - 1);
        _exit(127);
    }

    /* Parent process */
    free(cmd);
    free(cwd);
    free_string_array(argv);
    free_string_array(envp);

    jint pid_val = (jint)pid;
    (*env)->SetIntArrayRegion(env, jpid_out, 0, 1, &pid_val);
    return (jint)ptm;
}

JNIEXPORT void JNICALL
Java_app_pi_runtime_PiPtyNative_setPtyWindowSize(
    JNIEnv *env,
    jclass clazz,
    jint fd,
    jint rows,
    jint cols,
    jint width_px,
    jint height_px
) {
    (void)env;
    (void)clazz;
    if (fd < 0) return;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = clamp_ushort(rows, 24);
    ws.ws_col = clamp_ushort(cols, 80);
    ws.ws_xpixel = clamp_ushort(width_px, 0);
    ws.ws_ypixel = clamp_ushort(height_px, 0);
    (void)ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_app_pi_runtime_PiPtyNative_waitForProcess(
    JNIEnv *env,
    jclass clazz,
    jint pid
) {
    (void)env;
    (void)clazz;
    if (pid <= 0) return -1;
    int status = 0;
    pid_t res;
    do {
        res = waitpid((pid_t)pid, &status, 0);
    } while (res < 0 && errno == EINTR);
    if (res < 0) return -1;
    if (WIFEXITED(status)) return (jint)WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return (jint)(128 + WTERMSIG(status));
    return -1;
}

JNIEXPORT jintArray JNICALL
Java_app_pi_runtime_PiPtyNative_createPipe(
    JNIEnv *env,
    jclass clazz
) {
    (void)clazz;
    int fds[2];
    if (pipe2(fds, O_CLOEXEC | O_NONBLOCK) != 0) {
        return NULL;
    }
    jintArray arr = (*env)->NewIntArray(env, 2);
    if (!arr) {
        close(fds[0]);
        close(fds[1]);
        return NULL;
    }
    jint vals[2] = { (jint)fds[0], (jint)fds[1] };
    (*env)->SetIntArrayRegion(env, arr, 0, 2, vals);
    return arr;
}

JNIEXPORT jint JNICALL
Java_app_pi_runtime_PiPtyNative_readPty(
    JNIEnv *env,
    jclass clazz,
    jint ptm_fd,
    jint cancel_fd,
    jobject direct_buf,
    jint capacity
) {
    (void)clazz;
    if (ptm_fd < 0 || cancel_fd < 0 || !direct_buf || capacity <= 0) {
        return -1;
    }
    void *buf = (*env)->GetDirectBufferAddress(env, direct_buf);
    if (!buf) {
        return -1;
    }

    struct pollfd pfds[2];
    pfds[0].fd = ptm_fd;
    pfds[0].events = POLLIN;
    pfds[0].revents = 0;
    pfds[1].fd = cancel_fd;
    pfds[1].events = POLLIN;
    pfds[1].revents = 0;

    for (;;) {
        int rc = poll(pfds, 2, -1);
        if (rc < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (pfds[1].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL)) {
            return -2;
        }
        if (pfds[0].revents & POLLIN) {
            ssize_t n;
            do {
                n = read(ptm_fd, buf, (size_t)capacity);
            } while (n < 0 && errno == EINTR);
            if (n > 0) return (jint)n;
            return 0;
        }
        if (pfds[0].revents & (POLLHUP | POLLERR | POLLNVAL)) {
            return 0;
        }
    }
}

JNIEXPORT jint JNICALL
Java_app_pi_runtime_PiPtyNative_writePty(
    JNIEnv *env,
    jclass clazz,
    jint ptm_fd,
    jbyteArray data,
    jint offset,
    jint length
) {
    (void)clazz;
    if (ptm_fd < 0 || !data || offset < 0 || length < 0) {
        return -EINVAL;
    }
    if (length == 0) return 0;

    jsize arr_len = (*env)->GetArrayLength(env, data);
    if (offset > arr_len || length > arr_len - offset) {
        return -EINVAL;
    }

    uint8_t stack_buf[4096];
    uint8_t *buf = stack_buf;
    if (length > (jint)sizeof(stack_buf)) {
        buf = (uint8_t *)malloc((size_t)length);
        if (!buf) return -ENOMEM;
    }

    (*env)->GetByteArrayRegion(env, data, offset, length, (jbyte *)buf);
    if ((*env)->ExceptionCheck(env)) {
        if (buf != stack_buf) free(buf);
        return -EINVAL;
    }

    size_t written = 0;
    size_t total = (size_t)length;
    int err = 0;
    while (written < total) {
        ssize_t n = write(ptm_fd, buf + written, total - written);
        if (n > 0) {
            written += (size_t)n;
            continue;
        }
        if (n < 0 && errno == EINTR) {
            continue;
        }
        err = (n < 0 && errno != 0) ? -errno : -EIO;
        break;
    }

    if (buf != stack_buf) free(buf);
    return (jint)err;
}

JNIEXPORT void JNICALL
Java_app_pi_runtime_PiPtyNative_signalCancel(
    JNIEnv *env,
    jclass clazz,
    jint write_fd
) {
    (void)env;
    (void)clazz;
    if (write_fd < 0) return;
    uint8_t b = 1;
    (void)write(write_fd, &b, 1);
}

JNIEXPORT void JNICALL
Java_app_pi_runtime_PiPtyNative_closeFd(
    JNIEnv *env,
    jclass clazz,
    jint fd
) {
    (void)env;
    (void)clazz;
    if (fd >= 0) {
        close(fd);
    }
}
