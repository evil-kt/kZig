// This adapter is needed only when the closed program uses both subsystems.
pub const kzt_WorkerRegistration = kzt_Registration;

pub fn kzt_observe_worker(heap: *kzt_GC.Heap) void {
    kzt_thread.?.observeLocal(heap);
}
