#include "manualobject.h"
int main(void) {
    for (int i = 0; i < 100; i++) {
        if (manual_class(40) != 42 || kzig_last_error()) return 1;
    }
    return 0;
}
