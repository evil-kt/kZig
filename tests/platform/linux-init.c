// PID 1 in the disposable, diskless Linux test guest. Execute each artifact
// as an ordinary process and verify its stdout and exit status.
#define _POSIX_C_SOURCE 200809L
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

static void finish(int passed) {
    printf("KZIG_LINUX_%s\n", passed ? "OK 42" : "FAILED");
    fflush(stdout);
    for (;;) pause();
}

static void check(const char *path, const char *input, const char *expected) {
    int pipefd[2];
    if (pipe(pipefd)) finish(0);
    pid_t pid = fork();
    if (pid < 0) finish(0);
    if (!pid) {
        close(pipefd[0]);
        if (dup2(pipefd[1], STDOUT_FILENO) < 0) _exit(126);
        close(pipefd[1]);
        execl(path, path, input, (char *)NULL);
        perror(path);
        _exit(127);
    }
    close(pipefd[1]);
    char result[512];
    size_t used = 0;
    while (used + 1 < sizeof result) {
        ssize_t n = read(pipefd[0], result + used, sizeof result - 1 - used);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) finish(0);
        if (n == 0) break;
        used += (size_t)n;
    }
    result[used] = 0;
    close(pipefd[0]);
    int status;
    if (waitpid(pid, &status, 0) != pid) finish(0);
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0 ||
        used != strlen(expected) || memcmp(result, expected, used)) {
        printf("FAIL %s status=%d result=%s\n", path, status, result);
        finish(0);
    }
    printf("PASS %s%s%s\n", path, input ? " " : "", input ? input : "");
    fflush(stdout);
}

int main(void) {
#ifdef KZIG_TARGET_LIBS
    check("/glibc", NULL, "");
    check("/musl", NULL, "");
    check("/hosted-glibc", NULL, "hosted 42\n");
    check("/hosted-glibc", " ３４ ", "hosted 34\n");
#else
    check("/hosted", NULL, "hosted 42\n");
    check("/hosted", " ３４ ", "hosted 34\n");
    check("/hosted", "2147483648", "hosted 42\n");
    check("/locations", NULL, "");
    check("/nullableroots", NULL, "");
    check("/pointers", NULL, "");
    check("/buffers", NULL, "");
    check("/strings", NULL, "");
    check("/shared", NULL, "");
    check("/sharedvalues", NULL, "");
    check("/handleviews", NULL, "");
    check("/weak", NULL, "");
    check("/atomics", NULL, "");
    check("/monitors", NULL, "");
    check("/tasks", NULL, "");
    check("/workers", NULL, "");
    check("/blocking", NULL, "KZIG_INPUT_OK 42\n");
    check("/snapshot", NULL, "");
    check("/scopetargets", NULL, "");
    check("/trace", NULL, "");
#endif
    finish(1);
}
