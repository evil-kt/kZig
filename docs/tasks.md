# F03 · 局部任务实验

[实施状态](../TODO.md#later) · [Kotlin 样例](../tests/tasks/Tasks.kt) · [运行时](../runtime/experimental/task.zig) · [独立测试](../runtime/task_test.zig)

`--experimental-tasks` 是独立开关。默认编译路径不会加载实验声明或生成任务代码。该实验使用原版 K2 对 `suspend` lambda 做类型检查。暂时中止在显式的 `yieldNow()`，由调用方选择下次恢复的时间。没有后台线程、任务队列或通用协程调度器。

```kotlin
import kzig.*
import kzig.experimental.*

class Counter(val x: Int)

@CExport
fun calculate(n: Int): Int {
    val job = task {
        val first = Counter(n)
        yieldNow()
        first.x + 2
    }
    while (!job.resume()) LocalGC.collect()
    return job.result()
}
```

```sh
"$KZIG" compile tests/tasks/Tasks.kt --experimental-tasks --gc-stress --dump-analysis --emit-header -o build/tasks/tasks.zig
zig test runtime/task_test.zig
zig test runtime/task_bench.zig -O ReleaseFast
```

## 当前约束

- 用本地 `val` 持有任务，结果类型为 Int。只接受顺序语句间的挂起点和包住整个任务的可验证清理块。会逃出当前栈帧的任务、嵌套任务、跨挂起 Ref、动态擦除、可变捕获及不透明调用在编译时拒绝。
- `resume()` 返回 false 表示已暂停，返回 true 表示完成。失败在当前恢复调用处按 kZig 异常路径传播。只有正常完成后能调用 `result()`。终态不能重复恢复。
- `cancel()` 成功时返回 true。取消未运行的任务不进入其 try 或 finally。退出拥有任务的作用域会取消尚未结束的任务。已开始任务的清理恰好执行一次，清理本身暂不允许分配或抛错。
- 定义任务时捕获不可变输入。跨段活跃的局部值放进有类型的状态帧，其余变量保留在当前段内。任务帧在本地堆上登记独立强根，因此可以先取消较早挂起的任务。清理完成后解绑。
- 未支持任意 suspend 函数、挂起中的循环或嵌套异常处理、跨线程恢复带引用的帧、跨时段持有 Arena。实验任务需本地 GC，KLIB 缓存将实验声明纳入独立的输入键。运行时迁移对照不构成语言 API。

## 数据与暂定选择

[原生调用方](../tests/tasks/tasks.c) 在 Debug 和 ReleaseFast 下交错恢复两个编译生成的任务。压力回收观察到存活数依次为 2、3、2、0，用户回调次序为 123456。独立 Zig 用例验证清理失败、非栈序取消、错误线程恢复和一次性迁移。128 次取消与迁移竞争中，只有一个状态转换成功。跨线程对照限制为显式允许迁移的无引用状态和按地址传递的一次性票据。

[基准](../runtime/task_bench.zig) 比较预分配的连续槽表和独立根节点。预热 3 次后取 21 次中位数。65,536 个任务时，每槽分别为 16 B 和 40 B，登记 29.3 与 101.7 微秒，交错取消一半用时 25.2 与 82.9 微秒，随后整轮回收 132.8 与 117.4 微秒。见[原始结果](measurements/tasks-20261227.txt)。

连续表测量没有包含扩容、空闲槽回收和稳定索引成本。局部试验保留独立节点，便于无需附加分配就能单独解绑。是否为长期调度器采用槽表，以及取消与完成竞争时应用应看到何种结果，留待后续评审。
