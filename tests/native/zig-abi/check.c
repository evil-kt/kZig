#include "ptr.h"
#include <assert.h>
int main(void) {
    int32_t x = 41;
    int32_t *p = &x;
    assert(pass(p) == p && x == 42);
    assert(readPtr(p) == 42 && readNested(&p) == 42);
    assert(optionalPtr(0) == 0 && optionalPtr(p) == p);
    assert(raw(p) == p && raw(0) == 0);
    assert(width() == sizeof p && arrayBytes()==12);
    assert(rawIsNull(0) && !rawIsNull(p));
    K_Block block = {{2, 3, 9}, 3};
    assert(blockTotal(&block) == 42 && sizeof(K_Block) == 16);
    return 0;
}
