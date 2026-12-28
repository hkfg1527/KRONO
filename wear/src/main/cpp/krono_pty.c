#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define FRAME_LIMIT 4096
#define WAIT_LIMIT 250
#define SHELL_PATH "/system/bin/sh"
#define FN(name) Java_com_example_myapplication_agent_terminal_NativePty_pty##name

struct handle { int master; pid_t child; };

static struct handle *from_id(jlong id) { return (struct handle *) (uintptr_t) id; }

static int dimensions(jint rows, jint cols) {
    return rows >= 8 && rows <= 160 && cols >= 16 && cols <= 320;
}

static int resize_fd(int fd, jint rows, jint cols) {
    struct winsize ws = {0};
    ws.ws_row = (unsigned short) rows;
    ws.ws_col = (unsigned short) cols;
    return ioctl(fd, TIOCSWINSZ, &ws) == 0;
}

static int ensure_non_stdio_fd(int fd) {
    if (fd < 0 || fd > 2) return fd;
    int moved = fcntl(fd, F_DUPFD_CLOEXEC, 3);
    close(fd);
    return moved;
}

static void wait_child(pid_t pid) {
    while (waitpid(pid, NULL, 0) == -1 && errno == EINTR) {}
}

static void discard_child(pid_t pid) {
    // The child has not been reaped: the PID cannot already name a different owner.
    if (pid > 0) {
        kill(-pid, SIGKILL);
        kill(pid, SIGKILL);
        wait_child(pid);
    }
}

static void close_inherited(int keep, unsigned int limit) {
#if defined(SYS_close_range) && !defined(__ANDROID__)
    if ((keep <= 3 || syscall(SYS_close_range, 3U, (unsigned int) keep - 1U, 0U) == 0) &&
        syscall(SYS_close_range, (unsigned int) keep + 1U, UINT_MAX, 0U) == 0) return;
#endif
    for (unsigned int fd = 3; fd < limit; ++fd) {
        if ((int) fd != keep) close((int) fd);
    }
}

static void child_fail(int error_pipe) {
    char failed = 1;
    ssize_t ignored = write(error_pipe, &failed, sizeof(failed));
    (void) ignored;
    _exit(126);
}

JNIEXPORT jlong JNICALL FN(Open)(JNIEnv *env, jobject self, jstring directory, jint rows, jint cols) {
    (void) self;
    if (!directory || !dimensions(rows, cols) || getuid() == 0 || geteuid() != getuid() || getegid() != getgid()) return 0;
    const char *source = (*env)->GetStringUTFChars(env, directory, NULL);
    if (!source) return 0;
    char path[PATH_MAX];
    size_t len = strlen(source);
    if (len >= sizeof(path) || source[0] != '/') {
        (*env)->ReleaseStringUTFChars(env, directory, source);
        return 0;
    }
    memcpy(path, source, len + 1);
    (*env)->ReleaseStringUTFChars(env, directory, source);

    struct rlimit maxfd;
    if (getrlimit(RLIMIT_NOFILE, &maxfd) != 0 || maxfd.rlim_cur > INT_MAX) return 0;
    int master = ensure_non_stdio_fd(posix_openpt(O_CLOEXEC | O_RDWR | O_NOCTTY | O_NONBLOCK));
    if (master < 0) return 0;
    int errors[2];
    char slave_path[128];
    if (grantpt(master) != 0 || unlockpt(master) != 0 ||
        ptsname_r(master, slave_path, sizeof(slave_path)) != 0 ||
        !resize_fd(master, rows, cols) || pipe2(errors, O_CLOEXEC) != 0) {
        close(master);
        return 0;
    }
    errors[0] = ensure_non_stdio_fd(errors[0]);
    errors[1] = ensure_non_stdio_fd(errors[1]);
    if (errors[0] < 0 || errors[1] < 0) {
        if (errors[0] >= 0) close(errors[0]);
        if (errors[1] >= 0) close(errors[1]);
        close(master);
        return 0;
    }
    pid_t owner = getpid();
    pid_t child = fork();
    if (child == 0) {
        close(errors[0]);
        // No JNI, heap allocation, or managed code after fork. No caller-controlled argv/env.
        if (prctl(PR_SET_PDEATHSIG, SIGKILL, 0L, 0L, 0L) != 0 || getppid() != owner ||
            prctl(PR_SET_NO_NEW_PRIVS, 1L, 0L, 0L, 0L) != 0 ||
            setsid() < 0 || chdir(path) != 0) child_fail(errors[1]);

        int slave = open(slave_path, O_RDWR | O_NOCTTY);
        if (slave < 0 || ioctl(slave, TIOCSCTTY, 0) != 0) child_fail(errors[1]);
        for (int fd = 0; fd <= 2; ++fd) if (dup2(slave, fd) < 0) child_fail(errors[1]);
        close_inherited(errors[1], (unsigned int) maxfd.rlim_cur);

        sigset_t mask;
        sigemptyset(&mask);
        sigprocmask(SIG_SETMASK, &mask, NULL);
        struct sigaction action = {0};
        action.sa_handler = SIG_DFL;
        sigemptyset(&action.sa_mask);
        const int defaults[] = {SIGHUP, SIGINT, SIGQUIT, SIGTERM, SIGPIPE, SIGTSTP, SIGTTIN, SIGTTOU};
        for (size_t j = 0; j < sizeof(defaults) / sizeof(*defaults); ++j) {
            sigaction(defaults[j], &action, NULL);
        }
        // Keep ordinary children in this session's group rather than creating job groups.
        char *const argv[] = {"sh", "-i", "+m", NULL};
        char *const sanitized_env[] = {
            "PATH=/system/bin", "TERM=xterm", "LANG=C.UTF-8", NULL
        };
        execve(SHELL_PATH, argv, sanitized_env);
        child_fail(errors[1]);
    }
    close(errors[1]);
    if (child < 0) {
        close(errors[0]); close(master);
        return 0;
    }

    struct pollfd handshake = {.fd = errors[0], .events = POLLIN};
    char failure;
    int signaled = poll(&handshake, 1, 1200);
    ssize_t handshake_result = signaled > 0 ? read(errors[0], &failure, sizeof(failure)) : -1;
    close(errors[0]);
    if (handshake_result != 0) {
        close(master); discard_child(child);
        return 0;
    }
    if (handshake_result == 0) {
        pid_t child_exited;
        do {
            child_exited = waitpid(child, NULL, WNOHANG);
        } while (child_exited < 0 && errno == EINTR);
        if (child_exited != 0) {
            if (child_exited < 0 && errno != ECHILD) discard_child(child);
            close(master);
            return 0;
        }
    }
    struct handle *result = malloc(sizeof(*result));
    if (!result) {
        close(master); discard_child(child);
        return 0;
    }
    result->master = master;
    result->child = child;
    return (jlong) (uintptr_t) result;
}

static int ready(int fd, short events, jint wait, int draining) {
    struct pollfd request = {.fd = fd, .events = events};
    if (wait < 0) wait = 0;
    if (wait > WAIT_LIMIT) wait = WAIT_LIMIT;
    int result = poll(&request, 1, wait);
    if (result < 0 && errno == EINTR) return 0;
    if (result <= 0) return result;
    // Never discard bytes delivered together with Hangup.
    if (request.revents & events) return 1;
    if (draining && (request.revents & POLLHUP)) return 1;
    return -1;
}

JNIEXPORT jint JNICALL FN(Read)(JNIEnv *env, jobject self, jlong id, jbyteArray bytes, jint wait) {
    (void) self;
    if (!id || !bytes) return -1;
    struct handle *h = from_id(id);
    jsize len = (*env)->GetArrayLength(env, bytes);
    if (len <= 0 || len > FRAME_LIMIT) return -1;
    int preparation = ready(h->master, POLLIN, wait, 1);
    if (preparation <= 0) return preparation;
    jbyte chunk[FRAME_LIMIT];
    ssize_t n = read(h->master, chunk, (size_t) len);
    if (n < 0 && (errno == EAGAIN || errno == EINTR)) return 0;
    if (n <= 0) return -1;
    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize) n, chunk);
    return (jint) n;
}

JNIEXPORT jint JNICALL FN(Write)(JNIEnv *env, jobject self, jlong id, jbyteArray bytes, jint wait) {
    (void) self;
    if (!id || !bytes) return -1;
    struct handle *h = from_id(id);
    jsize len = (*env)->GetArrayLength(env, bytes);
    if (len <= 0 || len > FRAME_LIMIT) return -1;
    int preparation = ready(h->master, POLLOUT, wait, 0);
    if (preparation <= 0) return preparation;
    jbyte chunk[FRAME_LIMIT];
    (*env)->GetByteArrayRegion(env, bytes, 0, len, chunk);
    if ((*env)->ExceptionCheck(env)) return -1;
    ssize_t n = write(h->master, chunk, (size_t) len);
    if (n < 0 && (errno == EAGAIN || errno == EINTR)) return 0;
    return n < 0 ? -1 : (jint) n;
}

JNIEXPORT jboolean JNICALL FN(Resize)(JNIEnv *env, jobject self, jlong id, jint rows, jint cols) {
    (void) env; (void) self;
    return id && dimensions(rows, cols) && resize_fd(from_id(id)->master, rows, cols);
}

JNIEXPORT void JNICALL FN(Close)(JNIEnv *env, jobject self, jlong id) {
    (void) env; (void) self;
    if (id) {
        struct handle *h = from_id(id);
        close(h->master);
        discard_child(h->child);
        free(h);
    }
}
