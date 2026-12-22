package io.kbrag.app.index;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IndexTaskDispatcherTest {

    private static final String VERSION_ID = "dv_1";

    private final Deque<Runnable> queue = new ArrayDeque<>();
    private final IndexTaskDispatcher dispatcher = new IndexTaskDispatcher(queue::add);

    @Test
    void shouldReportAVersionAsInFlightUntilEverySubmissionFinished() {
        dispatcher.dispatch(VERSION_ID, () -> { });
        dispatcher.dispatch(VERSION_ID, () -> {
            throw new IllegalStateException("build crashed");
        });
        // 还在排队也算：否则大批量重建时排在后面的文档会被当成中断。
        assertTrue(dispatcher.isInFlight(VERSION_ID));

        queue.poll().run();
        assertTrue(dispatcher.isInFlight(VERSION_ID));

        queue.poll().run();
        assertFalse(dispatcher.isInFlight(VERSION_ID));
    }

    @Test
    void shouldNotStartQueuedBuildsOnceTheProcessIsStopping() {
        AtomicInteger started = new AtomicInteger();
        dispatcher.dispatch(VERSION_ID, started::incrementAndGet);

        dispatcher.stop();
        queue.poll().run();

        assertEquals(0, started.get());
    }

    @Test
    void shouldForgetAVersionTheExecutorRefused() {
        IndexTaskDispatcher refusing = new IndexTaskDispatcher(task -> {
            throw new RejectedExecutionException("shut down");
        });

        assertThrows(RejectedExecutionException.class, () -> refusing.dispatch(VERSION_ID, () -> { }));

        assertFalse(refusing.isInFlight(VERSION_ID));
    }
}
