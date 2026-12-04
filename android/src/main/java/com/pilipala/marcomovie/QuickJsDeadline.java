package com.pilipala.marcomovie;

import com.whl.quickjs.wrapper.QuickJSContext;
import java.io.IOException;

/**
 * Native instruction-loop cancellation for the build-pinned wrapper 3.2.3.
 *
 * <p>本地构建可能没有编译出这支 JNI 组件（例如 Windows 上 clang 被安全策略禁止写文件）。
 * 这种情况下降级为「无原生超时」：脚本照常执行，宿主调用仍按 JsEngine 自己的 deadline 与
 * 网络超时中断，只是死循环无法在指令级被打断。
 */
final class QuickJsDeadline {
    private static boolean loaded;
    private static boolean unavailable;
    private final long owner = Thread.currentThread().getId();
    private long handle;
    private long generation;

    private static synchronized void load() {
        if (loaded || unavailable) return;
        try {
            System.loadLibrary("movie-quickjs-deadline");
            loaded = true;
        } catch (LinkageError failure) {
            unavailable = true;
            AppLog.w("QuickJsDeadline", "native deadline unavailable, JS runs without loop guard", failure);
        }
    }

    QuickJsDeadline(QuickJSContext context) {
        load();
        if (unavailable) {
            handle = 0;
            return;
        }
        try {
            handle = attach0(context);
        } catch (LinkageError | RuntimeException failure) {
            unavailable = true;
            handle = 0;
            AppLog.w("QuickJsDeadline", "native deadline attach failed", failure);
        }
    }

    static final class Operation {
        private final long handle, generation;

        Operation(long handle, long generation) {
            this.handle = handle;
            this.generation = generation;
        }

        void cancel() {
            if (handle != 0) cancel0(handle, generation);
        }

        int finish() {
            return handle == 0 ? 0 : finish0(handle, generation);
        }
    }

    private void checkOwner() {
        if (owner != Thread.currentThread().getId())
            throw new IllegalStateException("QuickJS deadline must be managed on its owner thread");
    }

    Operation begin(long timeoutMillis) {
        checkOwner();
        if (unavailable || handle == 0 || generation == Long.MAX_VALUE)
            return new Operation(0, 0);
        long ticket = ++generation;
        try {
            arm0(handle, ticket, Math.max(1, Math.min(45000, timeoutMillis)));
        } catch (LinkageError failure) {
            unavailable = true;
            handle = 0;
            return new Operation(0, 0);
        }
        return new Operation(handle, ticket);
    }

    void close() {
        checkOwner();
        if (handle == 0) return;
        try {
            detach0(handle);
        } catch (LinkageError ignored) {
        }
        handle = 0;
    }

    private static native long attach0(QuickJSContext context);

    private static native void arm0(long handle, long generation, long timeoutMillis);

    private static native void cancel0(long handle, long generation);

    private static native int finish0(long handle, long generation);

    private static native void detach0(long handle);
}
