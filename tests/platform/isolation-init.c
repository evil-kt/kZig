// PID 1 for the isolation example. The host checks the serial output
// independently after this process checks every child's exit status.
#define _POSIX_C_SOURCE 200809L
#include <stdio.h>
#include <sys/wait.h>
#include <unistd.h>

static const char *cases[][3] = {
#include "isolation-cases.inc"
};

static void finish(int success) {
    puts(success ? "KZIG_ISOLATION_OK" : "KZIG_ISOLATION_FAILED");
    fflush(stdout);
    for (;;) pause();
}

int main(void) {
    const char *programs[] = {"/isolation", "/isolation-libc"};
    for (size_t p = 0; p < sizeof programs / sizeof programs[0]; ++p) {
        for (size_t i = 0; i < sizeof cases / sizeof cases[0]; ++i) {
            pid_t task = fork();
            if (task < 0) finish(0);
            if (!task) {
                execl(programs[p], programs[p], cases[i][0], cases[i][1], cases[i][2], (char *)NULL);
                _exit(127);
            }
            int status;
            if (waitpid(task, &status, 0) != task || !WIFEXITED(status) || WEXITSTATUS(status) != 0) {
                printf("FAIL %s case %zu\n", programs[p], i);
                finish(0);
            }
        }
    }
    finish(1);
}
