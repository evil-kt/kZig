#include "flat.h"
#include <stdio.h>
#include <stddef.h>
_Static_assert(sizeof(K_flat_A)==8 && offsetof(K_flat_A,y)==4, "A ABI");
_Static_assert(sizeof(K_flat_B)==12 && offsetof(K_flat_B,z)==8, "B ABI");
int main(void) {
    for(int n=-64;n<=64;n++) {
        int got=layouts(n);
        if(got!=81216 || kzig_last_error()) {fprintf(stderr,"layouts(%d) got %d err=%u\n",n,got,kzig_last_error()); return 1;}
        K_flat_B row=materialize(n);
        if(row.a.y!=n || row.a.x!=1 || row.z!=2 || first(row)!=n) return 2;
    }
    if(methods(12)!=42 || kzig_last_error()) return 3;
    if(survive(39)!=42 || kzig_last_error()) return 4;
    for(int n=0;n<=130;n++) {
        int got=bounded(n);
        if(n<=122 ? got!=n*(n-1)/2 || kzig_last_error() : kzig_last_error()!=10) return 5;
    }
    if(once()!=42 || kzig_last_error()) return 6;
    return 0;
}
