package crosis47.minecraft.papermcpackhoster;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Holds outbound order at one pipeline stage while an offered pack is fetched. */
final class DeferredPackWrites {
    private static final int MAX_PENDING_WRITES = 64;
    private static final int MAX_PENDING_BYTES = 1024 * 1024;

    private final ArrayDeque<Write> writes = new ArrayDeque<>();
    private Write waiting;
    private ScheduledFuture<?> deadline;
    private int pendingBytes;
    private long batchDeadline;

    boolean isWaiting() {
        return waiting != null;
    }

    void submit(ChannelHandlerContext context, Object message, ChannelPromise promise,
                Supplier<CompletableFuture<Void>> mirror, Runnable forward) {
        int bytes = message instanceof ByteBuf buffer ? buffer.readableBytes() : 0;
        if (waiting == null) {
            if (bytes > MAX_PENDING_BYTES) {
                forward.run();
                return;
            }
            var pending = mirror.get();
            if (pending == null || pending.isDone()) {
                forward.run();
                return;
            }
            var write = new Write(message, promise, mirror, forward, bytes);
            writes.add(write);
            pendingBytes += bytes;
            batchDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PackCatalog.DEMAND_TIMEOUT_MS);
            waitFor(context, write, pending);
            return;
        }

        if (writes.size() == MAX_PENDING_WRITES || bytes > MAX_PENDING_BYTES - pendingBytes) {
            forwardPending();
            forward.run();
            context.flush();
            return;
        }
        writes.add(new Write(message, promise, mirror, forward, bytes));
        pendingBytes += bytes;
    }

    private void waitFor(ChannelHandlerContext context, Write write, CompletableFuture<Void> pending) {
        waiting = write;
        deadline = context.executor().schedule(() -> resume(context, write),
                Math.max(0, batchDeadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        pending.whenComplete((result, failure) -> {
            try {
                context.executor().execute(() -> resume(context, write));
            } catch (RejectedExecutionException ignored) {
                // Channel teardown owns queued writes.
            }
        });
    }

    private void resume(ChannelHandlerContext context, Write write) {
        if (waiting != write) {
            return;
        }
        clearWait();
        forwardFirst();
        while (!writes.isEmpty()) {
            var next = writes.getFirst();
            var pending = batchDeadline > System.nanoTime() ? next.mirror().get() : null;
            if (pending != null && !pending.isDone()) {
                waitFor(context, next, pending);
                break;
            }
            forwardFirst();
        }
        context.flush();
    }

    private void forwardFirst() {
        var write = writes.removeFirst();
        pendingBytes -= write.bytes();
        write.forward().run();
    }

    void forwardPending() {
        clearWait();
        while (!writes.isEmpty()) {
            forwardFirst();
        }
    }

    void discardPending() {
        clearWait();
        while (!writes.isEmpty()) {
            var write = writes.removeFirst();
            ReferenceCountUtil.release(write.message());
            write.promise().tryFailure(new ClosedChannelException());
        }
        pendingBytes = 0;
    }

    private void clearWait() {
        waiting = null;
        if (deadline != null) {
            deadline.cancel(false);
            deadline = null;
        }
    }

    private record Write(Object message, ChannelPromise promise, Supplier<CompletableFuture<Void>> mirror,
                         Runnable forward, int bytes) {
    }
}
