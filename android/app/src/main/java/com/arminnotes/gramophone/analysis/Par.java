package com.arminnotes.gramophone.analysis;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/** Parallel loops over all CPU cores, in small chunks handed out on demand (big and little cores both stay busy). */
final class Par {
    static final int THREADS = Math.max(1, Runtime.getRuntime().availableProcessors());
    private static final ExecutorService POOL = Executors.newFixedThreadPool(THREADS, r -> {
        Thread t = new Thread(r, "gramophone-dsp");
        t.setDaemon(true);
        // below the UI and audio threads: analysis must never make the music or the screen stutter
        t.setPriority(Thread.NORM_PRIORITY - 2);
        return t;
    });

    interface Range { void run(int from, int to) throws Exception; }

    /**
     * body(from, to) over [0, n) in chunks of `chunk`, on up to job.maxThreads cores; rethrows the first failure.
     * If the job's limit is raised while this runs (a look-ahead became the song on the deck), more workers join.
     */
    static void chunks(int n, int chunk, Job job, Range body) throws Exception {
        if (n <= 0) return;
        AtomicInteger next = new AtomicInteger(0);
        int most = (n + chunk - 1) / chunk;
        List<Future<?>> fs = new ArrayList<>(Math.min(THREADS, most));
        Callable<Void> worker = () -> {
            int a;
            while ((a = next.getAndAdd(chunk)) < n) {
                job.check();
                body.run(a, Math.min(n, a + chunk));
            }
            return null;
        };
        try {
            for (;;) {
                int allowed = Math.min(Math.min(THREADS, Math.max(1, job.maxThreads)), most);
                while (fs.size() < allowed && next.get() < n) fs.add(POOL.submit(worker));
                boolean all = true;
                for (Future<?> f : fs) {
                    if (f.isDone()) { f.get(); continue; } // rethrows a failure
                    all = false;
                    try { f.get(50, TimeUnit.MILLISECONDS); } catch (TimeoutException ignored) { }
                    break; // look at the limit again
                }
                // a worker only stops once every chunk is handed out, so all of them done = all the work done
                if (all) return;
            }
        } catch (ExecutionException e) {
            next.set(n); // stop handing out work
            Throwable c = e.getCause();
            if (c instanceof Exception) throw (Exception) c;
            if (c instanceof Error) throw (Error) c;
            throw e;
        }
    }

    private Par() {}
}
