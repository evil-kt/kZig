#include <sys/resource.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
extern int32_t fill_heap(int32_t mode, size_t count, size_t *metadata);

int main(int argc, char **argv) {
    if (argc != 2) return 1;
    size_t metadata = 0;
    const int mode = atoi(argv[1]);
    int status = fill_heap(mode, 524288, &metadata);
    if (status) return status;
    struct rusage usage;
    if (getrusage(RUSAGE_SELF, &usage) != 0) return 4;
    long long size = usage.ru_maxrss;
#ifndef __APPLE__
    size *= 1024;
#endif
    printf("%d,%zu,%lld\n", mode, metadata, size);
    return 0;
}
