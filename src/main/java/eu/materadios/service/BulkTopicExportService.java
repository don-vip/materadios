package eu.materadios.service;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import eu.materadios.api.Topic;
import eu.materadios.api.TopicsResponse;
import eu.materadios.model.ExportedItem;
import eu.materadios.repository.ExportedItemRepository;

/**
 * Bulk export service for Matera public topics (publications): paginates all topics,
 * generates PDFs and uploads them to Google Drive.
 */
@Service
public class BulkTopicExportService {

    private static final Logger log = LoggerFactory.getLogger(BulkTopicExportService.class);

    public record Status(
            boolean running,
            String phase,
            long topicsProcessed,
            long errorsCount,
            String lastError,
            Instant startedAt,
            Instant finishedAt) {

        static final Status IDLE = new Status(false, "idle", 0, 0, null, null, null);
    }

    private final AtomicReference<Status> currentStatus = new AtomicReference<>(Status.IDLE);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);

    private final MateraApiService materaApiService;
    private final ExportService exportService;
    private final ExportedItemRepository repository;

    public BulkTopicExportService(MateraApiService materaApiService, ExportService exportService,
            ExportedItemRepository repository) {
        this.materaApiService = materaApiService;
        this.exportService = exportService;
        this.repository = repository;
    }

    public Status getStatus() {
        return currentStatus.get();
    }

    public synchronized boolean start() {
        if (running.get()) return false;
        running.set(true);
        cancelRequested.set(false);
        currentStatus.set(new Status(true, "running", 0, 0, null, Instant.now(), null));
        Thread.ofVirtual().name("bulk-topic-export").start(this::run);
        return true;
    }

    public void cancel() {
        cancelRequested.set(true);
    }

    private void run() {
        long topicsProcessed = 0;
        long errorsCount = 0;
        String lastError = null;
        Instant startedAt = currentStatus.get().startedAt();

        try {
            String after = null;
            do {
                if (cancelRequested.get()) break;

                TopicsResponse page = materaApiService.getTopics(after);
                for (Topic preview : page.results()) {
                    if (cancelRequested.get()) break;

                    long topicId = preview.id();
                    try {
                        String materaId = "topic:" + topicId;
                        Optional<ExportedItem> existing = repository.findByMateraId(materaId);

                        if (existing.isEmpty()) {
                            Topic full = materaApiService.getTopic(topicId);
                            exportService.saveTopicExport(full);
                            Optional<ExportedItem> saved = repository.findByMateraId(materaId);
                            if (saved.isPresent()) {
                                exportService.exportItemToGoogle(saved.get().getId());
                            }
                        } else if (!Boolean.TRUE.equals(existing.get().getExported())) {
                            exportService.exportItemToGoogle(existing.get().getId());
                        }

                        topicsProcessed++;
                    } catch (Exception ex) {
                        errorsCount++;
                        lastError = "Topic " + topicId + ": " + ex.getMessage();
                        log.error("Bulk topic export: failed topic {}", topicId, ex);
                        topicsProcessed++;
                    }

                    currentStatus.set(new Status(true, "running", topicsProcessed,
                            errorsCount, lastError, startedAt, null));
                }

                after = page.meta().has_next_page() ? page.meta().end_cursor() : null;
            } while (after != null);

        } catch (Exception ex) {
            log.error("Bulk topic export: fatal error", ex);
            currentStatus.set(new Status(false, "failed", topicsProcessed,
                    errorsCount + 1, ex.getMessage(), startedAt, Instant.now()));
            running.set(false);
            return;
        }

        String finalPhase = cancelRequested.get() ? "cancelled" : "done";
        currentStatus.set(new Status(false, finalPhase, topicsProcessed,
                errorsCount, lastError, startedAt, Instant.now()));
        running.set(false);
    }
}
