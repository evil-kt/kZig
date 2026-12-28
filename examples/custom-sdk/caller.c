#include "Custom.h"
#include <stdio.h>

int main(void) {
    int positive = extra(3);
    int negative = extra(-2);
    printf("%d %d\n", positive, negative);
    return positive != 32 || negative != 14;
}
