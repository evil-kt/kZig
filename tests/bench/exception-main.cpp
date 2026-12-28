#include <algorithm>
#include <array>
#include <chrono>
#include <cinttypes>
#include <cstdio>
#include <cstdlib>

extern "C" int32_t kzig_path(int32_t, int32_t);
extern "C" int32_t cpp_result(int32_t, int32_t);
extern "C" int32_t native_unwind(int32_t, int32_t);

static int32_t period;
static uint64_t cleanups;
static uint64_t checksum;
extern "C" bool should_fail(int32_t n) { return period && n % period == 0; }
extern "C" void finalized(int32_t depth) {
    ++cleanups;
    checksum = checksum * 31 + static_cast<uint64_t>(depth + 1);
}

int main() {
    constexpr std::size_t samples = 21;
    using Fn = int32_t (*)(int32_t, int32_t);
    const std::array<Fn, 3> functions = {kzig_path, cpp_result, native_unwind};
    const char *names[] = {"kzig_result", "cpp_result", "cpp_unwind"};
    std::puts("depth,period,calls,method,median_ns,cleanups,checksum");
    for (int depth : {0, 4, 16}) for (int every : {0, 1000, 100, 1}) {
        period = every;
        const int count = every == 1 ? 4000 : 40000;
        std::array<std::array<double, samples>, 3> times{};
        int64_t expected = 0;
        checksum = 0;
        for (int n = 0; n < count; ++n) {
            expected += should_fail(n) ? -1 : n + depth;
            for (int j = 0; j <= depth; ++j) finalized(j);
        }
        const auto ordered = checksum;
        for (std::size_t pass = 0; pass < samples + 3; ++pass) {
            for (int offset = 0; offset < 3; ++offset) {
                const std::size_t i = (offset + pass) % 3;
                int64_t sum = 0;
                cleanups = 0;
                checksum = 0;
                const auto start = std::chrono::steady_clock::now();
                for (int n = 0; n < count; ++n) sum += functions[i](n, depth);
                const auto elapsed = std::chrono::steady_clock::now() - start;
                if (sum != expected || cleanups != uint64_t(count) * (depth + 1) || checksum != ordered) {
                    std::fprintf(stderr, "Mismatch %s depth=%d period=%d\n", names[i], depth, every);
                    return 1;
                }
                if (pass >= 3) times[i][pass - 3] = std::chrono::duration<double, std::nano>(elapsed).count() / count;
            }
        }
        for (std::size_t i = 0; i < functions.size(); ++i) {
            std::sort(times[i].begin(), times[i].end());
            std::printf("%d,%d,%d,%s,%.3f,%" PRIu64 ",%" PRIu64 "\n",
                        depth, period, count, names[i], times[i][samples / 2], cleanups, checksum);
        }
    }
}
