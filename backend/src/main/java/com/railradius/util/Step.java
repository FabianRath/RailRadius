package com.railradius.util;

/**
 * Work that one thread does and others wait for. Whatever the work ends with, also with an OutOfMemoryError, those who
 * wait hear of it: nothing is allocated between its end and theirs, as with a full heap that would fail once more and
 * leave them waiting for ever.
 */
public final class Step<T> implements Runnable {

    // A thread that ended without a word is noticed after this time
    private static final long LIFE_CHECK_MS = 500;

    public interface Work<T> {
        T run() throws Exception;
    }

    private final Work<T> work;
    // Its own thread, if it has one, whose end is noticed too
    private volatile Thread runner;
    private T result;
    private Throwable failure;
    private boolean done;

    public Step(Work<T> work) {
        this.work = work;
    }

    /** A step that is done. */
    public static <T> Step<T> of(T result) {
        Step<T> step = new Step<>(() -> result);
        step.run();
        return step;
    }

    /** Starts the step on a daemon thread of its own that ends with it. */
    public static <T> Step<T> start(String threadName, Work<T> work) {
        Step<T> step = new Step<>(work);
        step.setRunner(Thread.ofPlatform().daemon().name(threadName).start(step));
        return step;
    }

    /** Names the thread that does nothing but this step. */
    public void setRunner(Thread runner) {
        this.runner = runner;
    }

    @Override
    public void run() {
        T made = null;
        Throwable thrown = null;
        try {
            made = work.run();
        } catch (Throwable e) {
            thrown = e;
        }
        synchronized (this) {
            result = made;
            failure = thrown;
            done = true;
            notifyAll();
        }
    }

    public synchronized boolean isDone() {
        return done;
    }

    /** Waits until the step is done, well or not, however often this thread is interrupted, which it stays. */
    public synchronized void await() {
        boolean interrupted = false;
        while (!done && (runner == null || runner.isAlive())) {
            try {
                wait(LIFE_CHECK_MS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** What the step ended with, null if it went well; waits for it. */
    public synchronized Throwable failure() {
        await();
        // An Error, as only one can have ended it, most likely for want of memory
        if (!done) return new InternalError("A thread ended without finishing its step");
        return failure;
    }

    /** Waits for the step and returns its result, or throws what it threw. */
    public T join() {
        Throwable thrown = failure();
        if (thrown instanceof RuntimeException e) throw e;
        if (thrown instanceof Error e) throw e;
        if (thrown != null) throw new IllegalStateException(thrown);
        return result;
    }
}
