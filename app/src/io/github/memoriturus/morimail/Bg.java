package io.github.memoriturus.morimail;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Tiny background-task helper: work on a background thread, result on the main thread. */
public class Bg {
    private static final ExecutorService EXEC = Executors.newFixedThreadPool(4);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public interface Work<T> { T run() throws Exception; }
    public interface Done<T> { void ok(T t); void fail(Exception e); }

    public static <T> void run(final Work<T> work, final Done<T> done) {
        EXEC.execute(new Runnable() {
            public void run() {
                try {
                    final T t = work.run();
                    MAIN.post(new Runnable() { public void run() { done.ok(t); } });
                } catch (final Exception e) {
                    MAIN.post(new Runnable() { public void run() { done.fail(e); } });
                }
            }
        });
    }
}
