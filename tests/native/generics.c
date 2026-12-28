#include "generics.h"

int main(void) {
    if (polymorphic(13) != 42) return 1;
    if (polymorphic(0) != 3) return 2;
    return 0;
}
