package com.reactor.rust.jobs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JobsStarterTest {

    @Test
    void engineConfigAndZoneOffsetWorkWithoutNative() {
        JobsConfig.EngineConfig cfg = JobsConfig.EngineConfig.persistent("/tmp/test.wal");
        assertTrue(cfg.toJson().contains("\"wal_path\":\"/tmp/test.wal\""));
        assertEquals(0, JobsConfig.resolveZoneOffsetSecs("UTC"));
        assertEquals(10_800, JobsConfig.resolveZoneOffsetSecs("Europe/Istanbul"));
    }

    @Test
    void fullJniWalCronRetryDlqReplayAndDispatcher(@TempDir Path tempDir) throws Exception {
        String libPath = System.getProperty("rust.jobs.lib.path");
        assumeTrue(libPath != null && Files.isRegularFile(Path.of(libPath)),
                "Skipping native JNI test without -Drust.jobs.lib.path");

        Path walFile = tempDir.resolve("jobs.wal");
        JobsConfig.EngineConfig cfg = new JobsConfig.EngineConfig(
                walFile.toString(), false, 32, 10_000, 10_000L, 1_000, 15L);

        // 1. Enqueue batch, test dedup, retry -> DLQ -> replay -> complete
        try (RustJobEngine eng = RustJobEngine.open(cfg)) {
            long id1 = eng.enqueue(new JobsConfig.JobSpec(
                    "invoice.send", "{\"id\":1}".getBytes(StandardCharsets.UTF_8), 0L, 10, 2, 20L, "dedup-1"));
            assertTrue(id1 > 0);
            assertEquals(0L, eng.enqueue(new JobsConfig.JobSpec(
                    "invoice.send", "dup".getBytes(StandardCharsets.UTF_8), 0L, 10, 2, 20L, "dedup-1")));

            List<JobsConfig.ReadyJob> b1 = eng.pollReady(10, 500L);
            assertEquals(1, b1.size());
            assertEquals(1, b1.get(0).attempt());
            assertTrue(eng.fail(id1, "transient error", true));

            List<JobsConfig.ReadyJob> b2 = eng.pollReady(10, 500L);
            assertEquals(1, b2.size());
            assertEquals(2, b2.get(0).attempt());
            assertFalse(eng.fail(id1, "permanent error", true)); // moved to DLQ
            assertTrue(eng.metricsPrometheus().contains("reactor_jobs_dlq 1"));

            assertEquals(1, eng.replayDlq(10));
            List<JobsConfig.ReadyJob> b3 = eng.pollReady(10, 500L);
            assertEquals(1, b3.size());
            eng.complete(id1);

            // Batch enqueue + dispatcher test
            List<JobsConfig.JobSpec> batch = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                batch.add(JobsConfig.JobSpec.immediate("email.notify", "{\"n\":" + i + "}"));
            }
            assertEquals(20L, eng.enqueueBatch(batch));

            CountDownLatch latch = new CountDownLatch(20);
            AtomicInteger processed = new AtomicInteger();
            eng.registerHandler("email.notify", job -> {
                processed.incrementAndGet();
                latch.countDown();
            });
            eng.startDispatcher(16, 50L);
            assertTrue(latch.await(5, TimeUnit.SECONDS));
            assertEquals(20, processed.get());

            // Register 1-second cron job
            CountDownLatch cronLatch = new CountDownLatch(1);
            eng.registerHandler("cron.tick", job -> cronLatch.countDown());
            eng.registerCron("cron.tick", "* * * * * *", "UTC", "ok".getBytes(StandardCharsets.UTF_8), 1, 50L);
            assertTrue(cronLatch.await(3, TimeUnit.SECONDS));

            // Enqueue one surviving job before shutdown to prove WAL crash recovery
            eng.enqueue(new JobsConfig.JobSpec(
                    "survive.restart", "durable".getBytes(StandardCharsets.UTF_8), 0L, 5, 3, 50L, ""));
        }

        // 2. Restart from WAL and verify job survived!
        try (RustJobEngine restarted = RustJobEngine.open(cfg)) {
            List<JobsConfig.ReadyJob> recovered = restarted.pollReady(10, 1_000L);
            assertTrue(recovered.stream().anyMatch(j -> "survive.restart".equals(j.jobType())
                    && "durable".equals(j.payloadUtf8())));
            for (JobsConfig.ReadyJob j : recovered) restarted.complete(j.id());
        }
    }
}
