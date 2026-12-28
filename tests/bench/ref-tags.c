// clang -std=c11 -O3 -Wall -Wextra tests/bench/ref-tags.c -o build/ref-tags && build/ref-tags
// Random independent reads, comparing mask costs only, without GC or dispatch.
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <inttypes.h>
#include <time.h>
#include <stdalign.h>
typedef uintptr_t Word;
typedef uint64_t Data;
_Static_assert(sizeof(Word) == 8, "comparison with 64-bit high-bit encoding");
#define LOW3 ((Word)7)
#define LOW2 ((Word)3)
#define HIGH3 (LOW3<<61)
#define SUM(name,mask) __attribute__((noinline)) Data name(const Word *refs,size_t n) { \
    Data sum=0; for(size_t i=0;i<n;++i)sum+=*(const Data *)(refs[i]&~(Word)(mask)); return sum; }
SUM(raw,0)
SUM(low2,LOW2)
SUM(low3,LOW3)
SUM(high3,HIGH3)
struct Descriptor { Word address; Word owner; Word tag; };
__attribute__((noinline)) static Data tagged(const Word *refs,size_t n) {
    Data sum=0;
    for(size_t i=0;i<n;i++){
        Word ref = refs[i], addr = ref & ~LOW2;
        if((ref & LOW2)==3) addr=((const struct Descriptor *)addr)->address;
        sum+=*(const Data *)addr;
    }
    return sum;
}
typedef Data (*Reader)(const Word *,size_t);
static uint64_t state=UINT64_C(0x316ae12e3dfc9871);
static uint64_t draw(void){state^=state<<13;state^=state>>7;state^=state<<17;return state;}
static double now_ns(void){
    struct timespec t; if(clock_gettime(CLOCK_MONOTONIC,&t)!=0)abort();
    return 1e9*t.tv_sec+t.tv_nsec;
}
static int cmp(const void *a,const void *b){
    double x=*(const double *)a,y=*(const double *)b;return (x>y)-(x<y);
}
static void layout(void){
    struct Vec3{float x,y,z;};
    struct Bytes{uint8_t a,b;};
    alignas(16) struct Vec3 v[4];
    alignas(16) struct Bytes bytes;
    printf("Vec3 sizeof=%zu align=%zu, y offset=%zu, low 3 bits of array element addresses:",sizeof(*v),alignof(struct Vec3),offsetof(struct Vec3,y));
    for(size_t j=0;j<4;j++)printf(" %u",(unsigned)((Word)&v[j]&LOW3));
    printf("\nVec3.y low bits=%u; Bytes.b low bits=%u\n",(unsigned)((Word)&v[0].y&LOW3),(unsigned)((Word)&bytes.b&LOW3));
}
enum{ROUNDS=31,CASES=7};
static void experiment(size_t n){
    const size_t passes=(1u<<22)/n;
    Data *data=malloc(sizeof(*data)*n);
    size_t *perm=malloc(sizeof(*perm)*n);
    struct Descriptor *descriptors=calloc(n,sizeof(*descriptors));
    if(!descriptors)abort();
    Word *refs[CASES];
    if(!data||!perm)abort();
    for(int q=0;q<CASES;q++){refs[q]=malloc(sizeof(Word)*n);if(!refs[q])abort();}
    Data expected=0;
    for(size_t i=0;i<n;i++){perm[i]=i;data[i]=draw();expected+=data[i];}
    for(size_t i=n-1;i>0;i--){size_t j=draw()%(i+1);size_t t=perm[i];perm[i]=perm[j];perm[j]=t;}
    for(size_t i=0;i<n;i++){
        Word p=(Word)&data[perm[i]], tag=perm[i]/(n/8);
        if(p&(LOW3|HIGH3)){fputs("This test requires 8-byte alignment and free top 3 bits.\n",stderr);exit(1);}
        refs[0][i]=p;
        refs[1][i]=p|(tag&LOW2);
        refs[2][i]=p|tag;
        refs[3][i]=p|(tag<<61);
        descriptors[perm[i]].address=p;
        refs[4][i]=p|(tag%3);
        refs[5][i]=((Word)&descriptors[perm[i]])|3;
        refs[6][i]=perm[i]%100==0?refs[5][i]:refs[4][i];
    }
    Reader fn[CASES]={raw,low2,low3,high3,tagged,tagged,tagged};
    const char *names[CASES]={"raw","low2","low3","high3","tag-fast","all-desc","1%-desc"};
    int order[CASES]={0,1,2,3,4,5,6};double times[CASES][ROUNDS];
    for(int r=-3;r<ROUNDS;r++){
        for(int k=CASES-1;k>0;k--){int j=draw()%(k+1);int t=order[k];order[k]=order[j];order[j]=t;}
        for(int k=0;k<CASES;k++){
            int idx=order[k];Reader f=fn[idx];Word *w=refs[idx];
            if(f(w,n)!=expected)abort();
            Data sum=0;double start=now_ns();
            for(size_t j=0;j<passes;j++){
                __asm__ volatile("" ::: "memory");
                sum+=f(w,n);
            }
            double end=now_ns();if(sum!=expected*passes)abort();
            if(r>=0)times[idx][r]=(end-start)/(n*passes);
        }
    }
    printf("N=%zu passes=%zu samples=%d checksum=%" PRIx64 "\n",n,passes,ROUNDS,expected);
    for(int k=0;k<CASES;k++){
        qsort(times[k],ROUNDS,sizeof(double),cmp);double median=times[k][ROUNDS/2];
        printf("%-6s %.4f ns/read (%.3fx raw) q1=%.4f q3=%.4f\n",names[k],median,median/times[0][ROUNDS/2],times[k][ROUNDS/4],times[k][ROUNDS*3/4]);
    }
    for(int k=0;k<CASES;k++)free(refs[k]);
    free(perm);free(data);free(descriptors);
}
int main(void){layout();experiment(1024);experiment(1u<<20);return 0;}
