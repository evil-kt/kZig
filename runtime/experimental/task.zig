pub const kzt_tasks = struct {
    //! F03 opt-in experiment. Excluded from ordinary target programs.
    //! A continuation owns its local state and is resumed only by its current
    //! thread. Cancellation requests can come from another thread. A separate,
    //! explicit transfer consumes a pointer-free suspended snapshot once.
    const std = @import("std");

    pub const Status = enum { ready, running, suspended, done, cancelled, failed, moved };

    pub fn Task(comptime GC: type, comptime Frame: type) type {
        return struct {
            const Self = @This();
            const Mailbox = enum(u8) { open, requested, moved, closed };

            // Tokens are passed by address; copying an occupied token is invalid.
            pub const Transfer = struct {
                const TokenState = enum(u8) { empty, writing, ready, used };
                state: std.atomic.Value(TokenState) = .init(.empty),
                frame: Frame = undefined,
            };

            heap: *GC.Heap,
            anchor: GC.Anchor = .{},
            frame: Frame,
            status: Status = .ready,
            owner: std.Thread.Id,
            mailbox: std.atomic.Value(Mailbox) = .init(.open),

            pub fn start(self: *Self, heap: *GC.Heap, initial: Frame) !void {
                if (heap.shared) return error.NotPrivate;
                self.* = .{ .heap = heap, .frame = initial, .owner = std.Thread.getCurrentId() };
                if (comptime GC.hasRefs(Frame)) try self.anchor.bind(heap, &self.frame);
            }

            fn ownerOnly(self: *Self) !void {
                if (self.owner != std.Thread.getCurrentId()) return error.WrongThread;
            }

            pub fn requestCancel(self: *Self) bool {
                return self.mailbox.cmpxchgStrong(.open, .requested, .acq_rel, .acquire) == null;
            }

            fn finish(self: *Self, reason: Status) !Status {
                // Keep the anchor visible even during allocations made by cleanup.
                defer if (self.anchor.heap != null) self.anchor.release() catch unreachable;
                const pending = self.mailbox.swap(.closed, .acq_rel);
                const terminal = if (pending == .requested and reason == .done) Status.cancelled else reason;
                self.frame.cleanup(self.heap, terminal) catch |err| {
                    self.status = .failed;
                    return err;
                };
                self.status = terminal;
                return terminal;
            }

            pub fn step(self: *Self) !Status {
                try self.ownerOnly();
                switch (self.status) {
                    .ready, .suspended => {},
                    .running => return error.ReentrantResume,
                    else => return error.Terminal,
                }
                self.status = .running;
                if (self.mailbox.load(.acquire) == .requested) return self.finish(.cancelled);
                const complete = self.frame.advance(self.heap) catch |err| {
                    _ = try self.finish(.failed);
                    return err;
                };
                if (complete) return self.finish(.done);
                if (self.mailbox.load(.acquire) == .requested) return self.finish(.cancelled);
                self.status = .suspended;
                return self.status;
            }

            pub fn relinquish(self: *Self, ticket: *Transfer) !void {
                try self.ownerOnly();
                if (self.status != .suspended) return error.NotSuspended;
                if (comptime GC.hasRefs(Frame) or !Frame.portable) return error.ThreadBound;
                if (ticket.state.cmpxchgStrong(.empty, .writing, .acq_rel, .acquire) != null) return error.Occupied;
                if (self.mailbox.cmpxchgStrong(.open, .moved, .acq_rel, .acquire) != null) {
                    ticket.state.store(.empty, .release);
                    return error.CancellationPending;
                }
                ticket.frame = self.frame;
                self.status = .moved;
                ticket.state.store(.ready, .release);
            }

            pub fn accept(self: *Self, heap: *GC.Heap, ticket: *Transfer) !void {
                if (comptime GC.hasRefs(Frame) or !Frame.portable) return error.ThreadBound;
                if (heap.shared) return error.NotPrivate;
                if (ticket.state.cmpxchgStrong(.ready, .used, .acq_rel, .acquire) != null) return error.InvalidTransfer;
                try self.start(heap, ticket.frame);
                self.status = .suspended;
            }
        };
    }
};
