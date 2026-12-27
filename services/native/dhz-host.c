/*
 * The far end of dhz, which the app that owns an Android user runs as itself. dhz is the program of the
 * terminal that asks such an owner over Dhizuku's protocol (common/pkgs/dhz in gt404/nix-configs), and its
 * shell as the owner is this program.
 *
 * A process that the owner starts for dhz never sees its input end and has no terminal, and when dhz is gone
 * the owner ends that process alone, not what it started. The command that this one starts sees the end, has
 * a terminal where dhz has one, and goes with us.
 *
 * An app may run a program from where an app is installed and not from its own data, so this one is packed
 * as a library of ours, and the owner runs it where Android unpacked it. The number in its name is the
 * protocol below. dhz looks for the name it speaks, so what changes here for dhz gets a new number, in
 * build.sh.
 *
 *   arguments   "pipe" and the command, or "terminal", the size as stty says it ("ROWS COLS"), TERM and
 *               the command
 *   input       frames: a byte for the kind, two bytes of length with the high one first, and the content.
 *               INPUT is for the command, END says that there is no more, SIZE is the terminal's new size.
 *   output      a zero byte ahead of everything the command writes
 *   status      the command's, or 128 and the signal that ended it
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <semaphore.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

enum { INPUT, END, SIZE };
enum { FAILED = 1 };

/* Our end of the pipe that the guard reads. */
static int guard;
/* Where the command's input goes: its pipe, or our end of its terminal. */
static int input;
/* The command's end of the terminal, or -1 between pipes. */
static int held = -1;
/* Told once the terminal has no more for us. */
static sem_t drained;

static void fail(const char *what) {
    dprintf(STDERR_FILENO, "dhz: %s: %s\n", what, strerror(errno));
    _exit(FAILED);
}

/* Writes all of it; -1 where the other end takes no more. */
static int put(int fd, const void *data, size_t length) {
    for (const char *at = data; length > 0; ) {
        ssize_t n = write(fd, at, length);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        at += n;
        length -= n;
    }
    return 0;
}

/* Reads that much, and returns less where the input ended first. */
static size_t get(int fd, void *data, size_t length) {
    size_t have = 0;
    while (have < length) {
        ssize_t n = read(fd, (char *) data + have, length - have);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        have += n;
    }
    return have;
}

/*
 * The guard ends all of the command's session when we go without a word. That is how we go when dhz is gone:
 * the owner ends us then. It reads a pipe that only we hold, first which session it is and then a byte, which
 * says that we are done and that what the command left running may stay. Hanging up the terminal would not do,
 * because what an app starts ignores SIGHUP; a shell that ignores SIGTERM too ends when its input does.
 */
static void watch(int word) {
    pid_t session;
    char done;
    if (get(word, &session, sizeof session) != sizeof session || get(word, &done, 1) == 1) _exit(0);
    DIR *all = opendir("/proc");
    for (struct dirent *each; all && (each = readdir(all)); ) {
        pid_t pid = atoi(each->d_name);
        if (pid > 0 && getsid(pid) == session) kill(pid, SIGTERM);
    }
    _exit(0);
}

/*
 * Starts the command in a session of its own, on the terminal of that name or with its input from that pipe,
 * and tells the guard. The command waits for our word in *go: the guard knows of it before it runs, and it
 * does not run at all if we are gone by then.
 */
static pid_t start(char **command, const char *terminal, int in, int *go) {
    int word[2];
    if (pipe2(word, O_CLOEXEC) < 0) fail("pipe");
    pid_t pid = fork();
    if (pid < 0) fail("fork");
    if (pid == 0) {
        char now;
        close(word[1]);
        close(guard);
        setsid();
        /* The first terminal that a session leader opens becomes its controlling one, which job control needs. */
        if (terminal && ((in = open(terminal, O_RDWR)) < 0 || dup2(in, STDOUT_FILENO) < 0 || dup2(in, STDERR_FILENO) < 0)) {
            fail(terminal);
        }
        if (dup2(in, STDIN_FILENO) < 0) fail("dup2");
        if (terminal && in > STDERR_FILENO) close(in);
        if (get(word[0], &now, 1) != 1) _exit(FAILED);
        execvp(command[0], command);
        int status = errno == ENOENT ? 127 : 126;
        dprintf(STDERR_FILENO, "dhz: %s: %s\n", command[0], strerror(errno));
        _exit(status);
    }
    close(word[0]);
    if (put(guard, &pid, sizeof pid) < 0) fail("guard");
    *go = word[1];
    return pid;
}

/* Gives the terminal the size that stty named on the other side, rows before columns. */
static void resize(const char *size) {
    struct winsize now = {0};
    if (sscanf(size, "%hu %hu", &now.ws_row, &now.ws_col) == 2) ioctl(held, TIOCSWINSZ, &now);
}

/* Hands on what dhz sends, frame by frame. */
static void *frames(void *unused) {
    static unsigned char content[65536];
    unsigned char head[3];
    (void) unused;
    while (get(STDIN_FILENO, head, sizeof head) == sizeof head) {
        size_t length = head[1] << 8 | head[2];
        if (get(STDIN_FILENO, content, length) != length) break;
        if (head[0] == INPUT) {
            put(input, content, length); /* the command may read no more while dhz is still there */
        } else if (head[0] == SIZE) {
            content[length] = 0;
            resize((char *) content);
        } else if (head[0] == END && held < 0) {
            close(input);
            return NULL;
        } else if (head[0] == END) {
            break; /* dhz lost its terminal */
        }
    }
    /* On a terminal, or cut off before END between pipes: dhz is gone, and the guard does the rest. */
    _exit(FAILED);
}

/* Carries what the command writes on its terminal. */
static void *output(void *unused) {
    char buffer[16384];
    (void) unused;
    for (ssize_t n; (n = read(input, buffer, sizeof buffer)) > 0 || (n < 0 && errno == EINTR); ) {
        if (n > 0 && put(STDOUT_FILENO, buffer, n) < 0) break;
    }
    sem_post(&drained);
    return NULL;
}

int main(int argc, char **argv) {
    int piped = argc > 2 && !strcmp(argv[1], "pipe");
    if (!piped && !(argc > 4 && !strcmp(argv[1], "terminal"))) {
        dprintf(STDERR_FILENO, "dhz: this is the far end of dhz, which starts it itself\n");
        return FAILED;
    }

    /* The guard comes first, while there is nothing of ours that it would hold open. */
    int word[2];
    if (pipe2(word, O_CLOEXEC) < 0) fail("pipe");
    pid_t watcher = fork();
    if (watcher < 0) fail("fork");
    if (watcher == 0) {
        close(word[1]);
        close(STDIN_FILENO);
        close(STDOUT_FILENO);
        close(STDERR_FILENO);
        watch(word[0]);
    }
    close(word[0]);
    guard = word[1];

    char terminal[64];
    int in = -1, go;
    pid_t command;
    if (piped) {
        int pipes[2];
        if (pipe2(pipes, O_CLOEXEC) < 0) fail("pipe");
        input = pipes[1];
        command = start(argv + 2, NULL, pipes[0], &go);
        close(pipes[0]);
    } else {
        input = open("/dev/ptmx", O_RDWR | O_NOCTTY | O_CLOEXEC);
        if (input < 0 || unlockpt(input) < 0 || ptsname_r(input, terminal, sizeof terminal) != 0) fail("/dev/ptmx");
        /*
         * Ours stays open until the command is done: with nothing on a terminal its other end cannot be read.
         */
        held = open(terminal, O_RDWR | O_NOCTTY | O_CLOEXEC);
        if (held < 0) fail(terminal);
        resize(argv[2]);
        setenv("TERM", argv[3], 1);
        command = start(argv + 4, terminal, in, &go);
    }

    /* From here on, so that the command does not start with it: a command that reads no more is no end of ours. */
    signal(SIGPIPE, SIG_IGN);
    if (put(STDOUT_FILENO, "", 1) < 0 || put(go, "", 1) < 0) fail("start");
    close(go);

    pthread_t carrier;
    sem_init(&drained, 0, 0);
    if (pthread_create(&carrier, NULL, frames, NULL) != 0) fail("thread");
    if (!piped && pthread_create(&carrier, NULL, output, NULL) != 0) fail("thread");

    int status;
    while (waitpid(command, &status, 0) < 0) {
        if (errno != EINTR) fail("wait");
    }
    if (!piped) {
        /* What is left on the terminal, but not for long: a job left in the background may keep it open for good. */
        struct timespec until;
        close(held);
        clock_gettime(CLOCK_REALTIME, &until);
        until.tv_nsec += 300000000;
        until.tv_sec += until.tv_nsec / 1000000000;
        until.tv_nsec %= 1000000000;
        while (sem_timedwait(&drained, &until) < 0 && errno == EINTR) {}
    }
    put(guard, "", 1);
    _exit(WIFSIGNALED(status) ? 128 + WTERMSIG(status) : WEXITSTATUS(status));
}
