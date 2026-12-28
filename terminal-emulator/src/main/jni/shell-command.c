// What com.termux.app.ShellCommand asks of the kernel and Java has no call for.

#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define UNUSED __attribute__((__unused__))

static void throw_errno(JNIEnv *env, const char *what)
{
    char words[256];
    snprintf(words, sizeof(words), "%s: %s", what, strerror(errno));
    (*env)->ThrowNew(env, (*env)->FindClass(env, "java/io/IOException"), words);
}

// The strings as exec wants them.
static char **copy_strings(JNIEnv *env, jobjectArray array)
{
    jsize length = (*env)->GetArrayLength(env, array);
    char **copy = calloc((size_t) length + 1, sizeof(char *));
    for (jsize i = 0; copy != NULL && i < length; i++) {
        jstring string = (*env)->GetObjectArrayElement(env, array, i);
        const char *bytes = (*env)->GetStringUTFChars(env, string, NULL);
        if (bytes != NULL) {
            copy[i] = strdup(bytes);
            (*env)->ReleaseStringUTFChars(env, string, bytes);
        }
        (*env)->DeleteLocalRef(env, string);
    }
    return copy;
}

static void free_strings(char **strings)
{
    for (char **string = strings; string != NULL && *string != NULL; string++) free(*string);
    free(strings);
}

static void __attribute__((__noreturn__)) become(char **argv, char **envp, const char *directory, int mask, pid_t like, const int given[3])
{
    if (mask >= 0) umask((mode_t) mask);
    if (like > 0) setpriority(PRIO_PROCESS, 0, getpriority(PRIO_PROCESS, (id_t) like));

    // The app ignores some signals (SIGHUP) and blocks others, and a program would keep both.
    for (int number = 1; number < 32; number++) signal(number, SIG_DFL);
    sigset_t all;
    sigfillset(&all);
    sigprocmask(SIG_UNBLOCK, &all, NULL);

    setsid();

    int kept[3];
    for (int i = 0; i < 3; i++) kept[i] = fcntl(given[i], F_DUPFD, 3);
    for (int i = 0; i < 3; i++) dup2(kept[i], i);

    // Without this the command could use the terminal but not be stopped from it, and would have no /dev/tty. The
    // kernel gives it to one session at a time: it refuses where the caller's still has it.
    for (int i = 0; i < 3; i++) {
        if (isatty(i) && ioctl(i, TIOCSCTTY, 0) == 0) break;
    }

    DIR *open_files = opendir("/proc/self/fd");
    if (open_files != NULL) {
        struct dirent *entry;
        while ((entry = readdir(open_files)) != NULL) {
            int fd = atoi(entry->d_name);
            if (fd > 2 && fd != dirfd(open_files)) close(fd);
        }
        closedir(open_files);
    }

    if (chdir(directory) != 0) perror(directory);
    execve(argv[0], argv, envp);
    perror(argv[0]);
    _exit(127);
}

// Starts a command on three descriptors, with nothing of ours between it and them, and returns its PID.
JNIEXPORT jint JNICALL
Java_com_termux_app_ShellCommand_start(JNIEnv *env, UNUSED jclass clazz, jobjectArray arguments,
                                       jobjectArray environment, jstring directory, jint mask, jint like,
                                       jint in, jint out, jint err)
{
    char **argv = copy_strings(env, arguments);
    char **envp = copy_strings(env, environment);
    const char *path = (*env)->GetStringUTFChars(env, directory, NULL);
    const int given[3] = {in, out, err};
    pid_t pid = -1;
    if (argv == NULL || envp == NULL || path == NULL) {
        errno = ENOMEM;
    } else {
        pid = fork();
        if (pid == 0) become(argv, envp, path, mask, like, given);
    }
    if (pid < 0) throw_errno(env, "fork");
    if (path != NULL) (*env)->ReleaseStringUTFChars(env, directory, path);
    free_strings(envp);
    free_strings(argv);
    return pid;
}

// Waits for a command that start() started. A signal that ended it counts as a shell counts it.
JNIEXPORT jint JNICALL
Java_com_termux_app_ShellCommand_waitFor(UNUSED JNIEnv *env, UNUSED jclass clazz, jint pid)
{
    int status;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return 127;
    }
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}

// A new terminal: the end that controls it, and the end that a command gets.
JNIEXPORT jintArray JNICALL
Java_com_termux_app_ShellCommand_openTerminal(JNIEnv *env, UNUSED jclass clazz, jint rows, jint columns)
{
    char name[64];
    jint ends[2] = {open("/dev/ptmx", O_RDWR | O_NOCTTY | O_CLOEXEC), -1};
    if (ends[0] >= 0 && grantpt(ends[0]) == 0 && unlockpt(ends[0]) == 0 && ptsname_r(ends[0], name, sizeof(name)) == 0) {
        ends[1] = open(name, O_RDWR | O_NOCTTY | O_CLOEXEC);
    }
    if (ends[1] < 0) {
        throw_errno(env, "/dev/ptmx");
        if (ends[0] >= 0) close(ends[0]);
        return NULL;
    }

    // As the app's own terminals have it (termux.c): UTF-8, and Ctrl+S stops nothing.
    struct termios modes;
    if (tcgetattr(ends[1], &modes) == 0) {
        modes.c_iflag |= IUTF8;
        modes.c_iflag &= ~(tcflag_t) (IXON | IXOFF);
        tcsetattr(ends[1], TCSANOW, &modes);
    }
    struct winsize size = {.ws_row = (unsigned short) rows, .ws_col = (unsigned short) columns};
    ioctl(ends[0], TIOCSWINSZ, &size);

    jintArray result = (*env)->NewIntArray(env, 2);
    if (result != NULL) (*env)->SetIntArrayRegion(env, result, 0, 2, ends);
    return result;
}

// The rest is for com.termux.app.ShellLauncher, a program that has a command started in here and has our side of the
// terminal: whichever of its three streams is one.

static int our_terminal(void)
{
    for (int fd = 0; fd < 3; fd++) if (isatty(fd)) return fd;
    return -1;
}

// Only the leader of a session can give up its terminal, and then the leader of another can have it.
JNIEXPORT jboolean JNICALL
Java_com_termux_app_ShellLauncher_leaveTerminal(UNUSED JNIEnv *env, UNUSED jclass clazz)
{
    if (getsid(0) != getpid()) return JNI_FALSE;
    int terminal = open("/dev/tty", O_RDWR | O_CLOEXEC);
    if (terminal < 0) return JNI_FALSE;
    // The kernel hangs up on whoever is in the foreground of a terminal that is left, and that is us.
    void (*before)(int) = signal(SIGHUP, SIG_IGN);
    bool left = ioctl(terminal, TIOCNOTTY) == 0;
    signal(SIGHUP, before);
    close(terminal);
    return left;
}

JNIEXPORT jboolean JNICALL
Java_com_termux_app_ShellLauncher_inForeground(UNUSED JNIEnv *env, UNUSED jclass clazz)
{
    return tcgetpgrp(our_terminal()) == getpgrp();
}

JNIEXPORT jintArray JNICALL
Java_com_termux_app_ShellLauncher_size(JNIEnv *env, UNUSED jclass clazz)
{
    struct winsize size = {0};
    ioctl(our_terminal(), TIOCGWINSZ, &size);
    const jint rows_and_columns[2] = {size.ws_row ? size.ws_row : 24, size.ws_col ? size.ws_col : 80};
    jintArray result = (*env)->NewIntArray(env, 2);
    if (result != NULL) (*env)->SetIntArrayRegion(env, result, 0, 2, rows_and_columns);
    return result;
}

JNIEXPORT void JNICALL
Java_com_termux_app_ShellLauncher_resize(UNUSED JNIEnv *env, UNUSED jclass clazz, jint terminal)
{
    struct winsize size;
    if (ioctl(our_terminal(), TIOCGWINSZ, &size) == 0) ioctl(terminal, TIOCSWINSZ, &size);
}

static struct termios modes_before;
static int raw_terminal = -1;

JNIEXPORT void JNICALL
Java_com_termux_app_ShellLauncher_makeRaw(UNUSED JNIEnv *env, UNUSED jclass clazz)
{
    int terminal = our_terminal();
    if (tcgetattr(terminal, &modes_before) != 0) return;
    struct termios raw = modes_before;
    cfmakeraw(&raw);
    if (tcsetattr(terminal, TCSANOW, &raw) == 0) raw_terminal = terminal;
}

JNIEXPORT void JNICALL
Java_com_termux_app_ShellLauncher_restore(UNUSED JNIEnv *env, UNUSED jclass clazz)
{
    if (raw_terminal >= 0) tcsetattr(raw_terminal, TCSANOW, &modes_before);
    raw_terminal = -1;
}

static int signal_pipe[2];

static void note_signal(int number)
{
    int error = errno;
    char byte = (char) number;
    if (write(signal_pipe[1], &byte, 1) < 0) {} // Full: then there is enough to pass on already.
    errno = error;
}

// All that a terminal or another program sends to have us end, stop or look again. SIGQUIT is the runtime's own.
JNIEXPORT void JNICALL
Java_com_termux_app_ShellLauncher_catchSignals(UNUSED JNIEnv *env, UNUSED jclass clazz)
{
    if (pipe2(signal_pipe, O_CLOEXEC) != 0) return;
    fcntl(signal_pipe[1], F_SETFL, O_NONBLOCK);
    struct sigaction action = {.sa_handler = note_signal, .sa_flags = SA_RESTART};
    const int numbers[] = {SIGHUP, SIGINT, SIGTERM, SIGTSTP, SIGCONT, SIGWINCH};
    for (size_t i = 0; i < sizeof(numbers) / sizeof(numbers[0]); i++) {
        struct sigaction before;
        sigaction(numbers[i], NULL, &before);
        // What was to be ignored (nohup) stays so.
        if (before.sa_handler != SIG_IGN) sigaction(numbers[i], &action, NULL);
    }
}

JNIEXPORT jint JNICALL
Java_com_termux_app_ShellLauncher_nextSignal(UNUSED JNIEnv *env, UNUSED jclass clazz)
{
    char byte;
    while (read(signal_pipe[0], &byte, 1) != 1) {
        if (errno != EINTR) pause();
    }
    return byte;
}

JNIEXPORT void JNICALL
Java_com_termux_app_ShellLauncher_stop(UNUSED JNIEnv *env, UNUSED jclass clazz)
{
    struct sigaction ours;
    sigaction(SIGTSTP, NULL, &ours);
    signal(SIGTSTP, SIG_DFL);
    raise(SIGTSTP); // To this thread, which is stopped with all others before it gets any further.
    sigaction(SIGTSTP, &ours, NULL);
}
