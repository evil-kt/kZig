#include "mutating.h"
int main(void) {
    return mutation() != 42 || kzig_last_error() != 0;
}
