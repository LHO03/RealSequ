package com.docversion;

import com.docversion.ai.ModuleSettings;
import com.docversion.dlp.DlpScanWakeupListener;
import com.docversion.dlp.DlpScanWorker;
import com.docversion.event.VersionEvents;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DlpScanWakeupListenerTest {

    @Test
    void createdAndUpdatedEventsWakeTheCorrectFullScanOnExecutorThread() throws InterruptedException {
        DlpScanWorker worker = mock(DlpScanWorker.class);
        DlpScanWakeupListener listener = new DlpScanWakeupListener(worker,
                new ModuleSettings(true, false, true));
        CountDownLatch completed = new CountDownLatch(2);
        List<String> versionIds = new CopyOnWriteArrayList<>();
        List<String> threadNames = new CopyOnWriteArrayList<>();
        String callerThread = Thread.currentThread().getName();
        when(worker.runPendingFullVersion(anyString())).thenAnswer(call -> {
            versionIds.add(call.getArgument(0));
            threadNames.add(Thread.currentThread().getName());
            completed.countDown();
            return true;
        });

        try {
            listener.onCreated(new VersionEvents.VersionCreated("file", "initial", 1, "alice"));
            listener.onUpdated(new VersionEvents.VersionUpdated("file", "initial", "revision",
                    "old-key", "new-key", "text/plain", "text/plain", 1, 2,
                    "alice", 123));

            assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(versionIds).containsExactly("initial", "revision");
            assertThat(threadNames).hasSize(2)
                    .allMatch(name -> name.startsWith("dlp-full-wakeup"))
                    .doesNotContain(callerThread);
            verify(worker).runPendingFullVersion("initial");
            verify(worker).runPendingFullVersion("revision");
        } finally {
            listener.shutdown();
        }
    }
}
