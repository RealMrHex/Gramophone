package com.arminnotes.gramophone.analysis;

import java.util.concurrent.CancellationException;

/** One song's analysis: can be cancelled (the listener skipped far away) and reports progress. */
public final class Job {
    public interface Progress { void report(double p, String stage); }

    public final String key;
    /**
     * How many cores this analysis may use. A look-ahead (the next song, analysed while this one plays) runs on 2:
     * slower, but it has minutes, and every core flat out is what makes a phone hot. Raised to all of them the moment
     * the song is actually wanted (Par picks the change up while it runs).
     */
    public volatile int maxThreads = Integer.MAX_VALUE;
    private final Progress progress;
    private volatile boolean cancelled;
    private String lastStage = "";
    private long lastAt;

    public Job(String key, Progress progress) { this.key = key; this.progress = progress; }

    public void cancel() { cancelled = true; }
    public boolean cancelled() { return cancelled; }

    void check() {
        if (cancelled) throw new CancellationException("cancelled");
    }

    /** at most ~12 updates a second, plus every change of stage */
    synchronized void report(double p, String stage) {
        long now = System.nanoTime();
        if (stage.equals(lastStage) && now - lastAt < 80_000_000L && p < 1) return;
        lastStage = stage; lastAt = now;
        progress.report(p, stage);
    }
}
