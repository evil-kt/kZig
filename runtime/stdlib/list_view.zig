// A covariant List view keeps the original owner. Element conversion happens
// on read so an alias can grow or replace elements without invalidating it.
fn kzt_list_view(comptime Source: type, comptime identity: bool, comptime tag: usize, allocator: kzt_std.mem.Allocator, owner: kzt_Ref) !kzt_Ref {
    const Adapter = struct {
        fn length(ref: kzt_Ref) i32 {
            return ref.ptr(kzt_Seq(Source)).size();
        }

        fn item(ref: kzt_Ref, index: i32, destination: kzt_std.mem.Allocator) anyerror!kzt_Dyn {
            const input = ref.ptr(kzt_Seq(Source)).get(index);
            const optional = @typeInfo(Source) == .@"struct" and @hasDecl(Source, "kzt_optional");
            if (optional and !input.has) return .none;
            const value = if (optional) input.payload else input;
            if (identity) return kzt_Dyn.reference(value, tag);
            return kzt_Dyn.boxed(try kzt_new(@TypeOf(value), destination, value), destination, tag);
        }
    };
    const view = try kzt_Seq(kzt_Dyn).init(allocator, 0, false);
    view.projection = .{ .owner = owner, .length = Adapter.length, .item = Adapter.item };
    return kzt_sequence_handle(view);
}
