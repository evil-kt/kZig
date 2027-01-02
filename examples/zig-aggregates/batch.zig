pub const State = enum(u8) { ready = 1, done = 7, _ };

pub const Job = struct {
    state: State,
    count: *i32,
};

pub fn process(jobs: []Job) []const Job {
    for (jobs) |*job| {
        if (job.state == .ready) {
            job.count.* += 1;
            job.state = .done;
        }
    }
    return jobs;
}
