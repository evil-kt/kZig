#include <cstdint>

extern "C" bool should_fail(int32_t);
extern "C" void finalized(int32_t);

struct Guard {
    int32_t depth;
    ~Guard() noexcept { finalized(depth); }
};

#ifdef UNWIND
struct Problem {};
__attribute__((noinline)) static int32_t dive(int32_t n, int32_t depth) {
    Guard cleanup{depth};
    if (depth) return dive(n, depth - 1) + 1;
    if (should_fail(n)) throw Problem{};
    return n;
}

extern "C" int32_t native_unwind(int32_t n, int32_t depth) {
    try {
        return dive(n, depth);
    } catch (const Problem&) {
        return -1;
    }
}
#else
struct Result {
    int32_t value;
    bool failed;
};

__attribute__((noinline)) static Result dive(int32_t n, int32_t depth) {
    Guard cleanup{depth};
    if (depth == 0) return {n, should_fail(n)};
    Result result = dive(n, depth - 1);
    if (!result.failed) ++result.value;
    return result;
}

extern "C" int32_t cpp_result(int32_t n, int32_t depth) {
    Result result = dive(n, depth);
    return result.failed ? -1 : result.value;
}
#endif
