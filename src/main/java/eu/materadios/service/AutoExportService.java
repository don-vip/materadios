package eu.materadios.service;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import eu.materadios.api.MailboxThread;
import eu.materadios.api.MailboxThreadsResponse;
import eu.materadios.api.PrivateTopic;
import eu.materadios.api.PrivateTopicsResponse;
import eu.materadios.api.Topic;
import eu.materadios.api.TopicsResponse;
import eu.materadios.repository.ExportedItemRepository;

@Service
public class AutoExportService {

    private static final Logger log = LoggerFactory.getLogger(AutoExportService.class);

    private static final int CHECK_INTERVAL_SECONDS = 60;
    private static final String[] WATCHED_TABS = {"inbox", "sent"};
    private static final int MAX_RECENT_EVENTS = 20;

    public record ExportEvent(Instant at, long threadId, String subject, int emailCount) {}

    public record Status(
            boolean enabled,
            String phase,        // idle | checking | exporting
            Instant lastCheck,
            Instant lastExport,
            List<ExportEvent> recentEvents) {}

    private static final Status DISABLED = new Status(false, "idle", null, null, List.of());

    private final AtomicBoolean enabled = new AtomicBoolean(false);
    private final AtomicReference<Status> currentStatus = new AtomicReference<>(DISABLED);
    private final ArrayDeque<ExportEvent> recentEvents = new ArrayDeque<>();

    private final MateraApiService materaApiService;
    private final ExportService exportService;
    private final ExportedItemRepository repository;

    public AutoExportService(MateraApiService materaApiService, ExportService exportService,
            ExportedItemRepository repository) {
        this.materaApiService = materaApiService;
        this.exportService = exportService;
        this.repository = repository;
    }

    public Status getStatus() {
        return currentStatus.get();
    }

    public synchronized boolean enable() {
        if (enabled.get()) return false;
        enabled.set(true);
        updateStatus("idle");
        Thread.ofVirtual().name("auto-export-loop").start(this::loop);
        return true;
    }

    public void disable() {
        enabled.set(false);
        // Status is updated by the loop when it exits; update immediately for responsiveness
        Status s = currentStatus.get();
        currentStatus.set(new Status(false, "idle", s.lastCheck(), s.lastExport(), s.recentEvents()));
    }

    private void loop() {
        while (enabled.get()) {
            try {
                check();
            } catch (Exception ex) {
                log.error("Auto-export check failed", ex);
                updateStatus("idle");
            }
            // Sleep CHECK_INTERVAL_SECONDS, waking every second to respect disable()
            for (int i = 0; i < CHECK_INTERVAL_SECONDS && enabled.get(); i++) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        Status s = currentStatus.get();
        currentStatus.set(new Status(false, "idle", s.lastCheck(), s.lastExport(), s.recentEvents()));
    }

    private void check() {
        setPhase("checking");

        // threadId → list of email IDs from preview that are not yet on disk
        List<long[]> toExport = new ArrayList<>(); // [threadId, newEmailCount]
        Set<Long> seen = new HashSet<>();

        for (String tab : WATCHED_TABS) {
            try {
                MailboxThreadsResponse page = materaApiService.getMailboxThreads(tab, null);
                for (MailboxThread preview : page.results()) {
                    if (!seen.add(preview.id())) continue;
                    long threadId = preview.id();

                    if (!exportService.isThreadOnDisk(threadId)) {
                        // Brand new thread
                        toExport.add(new long[]{threadId, 0});
                    } else if (preview.emails() != null) {
                        // Existing thread — check if preview contains email IDs not yet on disk
                        long newInPreview = preview.emails().stream()
                                .filter(e -> !exportService.isEmailOnDisk(threadId, e.id()))
                                .count();
                        if (newInPreview > 0) {
                            toExport.add(new long[]{threadId, newInPreview});
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("Auto-export: could not fetch tab '{}': {}", tab, ex.getMessage());
            }
        }

        Instant now = Instant.now();
        if (toExport.isEmpty()) {
            Status s = currentStatus.get();
            currentStatus.set(new Status(true, "idle", now, s.lastExport(), s.recentEvents()));
            return;
        }

        setPhase("exporting");
        log.info("Auto-export: {} thread(s) have new emails", toExport.size());

        List<ExportEvent> newEvents = new ArrayList<>();
        for (long[] entry : toExport) {
            if (!enabled.get()) break;
            long threadId = entry[0];
            try {
                MailboxThread full = materaApiService.getMailboxThread(threadId);
                // Only process emails not yet on disk — preserves Gmail state of existing emails
                exportService.exportMailboxThreadOnlyNew(full);
                // Idempotent: only imports emails with exported=false
                exportService.exportThreadToGoogle(threadId);
                // Count newly added emails (those just written to disk)
                // Use the preview count captured before export (isEmailOnDisk after export would give ~0)
                int count = (int) Math.max(entry[1], 1);
                String subject = full.emails() != null && !full.emails().isEmpty()
                        ? full.emails().get(0).subject() : "(no subject)";
                newEvents.add(new ExportEvent(Instant.now(), threadId, subject, count));
                log.info("Auto-export: exported {} new email(s) in thread {}", count, threadId);
            } catch (Exception ex) {
                log.error("Auto-export: failed thread {}", threadId, ex);
            }
        }

        // Check private topics (all pages)
        try {
            String ptAfter = null;
            do {
                PrivateTopicsResponse ptPage = materaApiService.getPrivateTopics(ptAfter);
                for (PrivateTopic preview : ptPage.results()) {
                    if (!enabled.get()) break;
                    long topicId = preview.id();
                    int storedCount = exportService.getStoredPrivateTopicMessageCount(topicId);
                    int previewCount = preview.messages() != null ? preview.messages().size() : 0;
                    if (storedCount == -1 || storedCount < previewCount) {
                        // New topic or new messages added
                        try {
                            PrivateTopic full = materaApiService.getPrivateTopic(topicId);
                            exportService.savePrivateTopicExport(full);
                            repository.findByMateraId("private_topic:" + topicId).ifPresent(item -> {
                                try {
                                    exportService.exportItemToGoogle(item.getId());
                                } catch (Exception ex) {
                                    log.error("Auto-export: failed to export private topic {} to Drive", topicId, ex);
                                }
                            });
                            String subject = full.title() != null ? full.title() : "(no title)";
                            int count = full.messages() != null ? full.messages().size() : 0;
                            newEvents.add(new ExportEvent(Instant.now(), topicId, subject, count));
                            log.info("Auto-export: exported private topic {} ({})", topicId, subject);
                        } catch (Exception ex) {
                            log.error("Auto-export: failed private topic {}", topicId, ex);
                        }
                    }
                }
                ptAfter = ptPage.meta().has_next_page() ? ptPage.meta().end_cursor() : null;
            } while (ptAfter != null && enabled.get());
        } catch (Exception ex) {
            log.warn("Auto-export: could not fetch private topics: {}", ex.getMessage());
        }

        // Check public topics / publications (all pages)
        try {
            String topicAfter = null;
            do {
                TopicsResponse topicPage = materaApiService.getTopics(topicAfter);
                for (Topic preview : topicPage.results()) {
                    if (!enabled.get()) break;
                    long topicId = preview.id();
                    int storedCount = exportService.getStoredTopicMessageCount(topicId);
                    int previewCount = preview.messages() != null ? preview.messages().size() : 0;
                    if (storedCount == -1 || storedCount < previewCount) {
                        try {
                            Topic full = materaApiService.getTopic(topicId);
                            exportService.saveTopicExport(full);
                            repository.findByMateraId("topic:" + topicId).ifPresent(item -> {
                                try {
                                    exportService.exportItemToGoogle(item.getId());
                                } catch (Exception ex) {
                                    log.error("Auto-export: failed to export topic {} to Drive", topicId, ex);
                                }
                            });
                            String subject = full.title() != null ? full.title() : "(no title)";
                            int count = full.messages() != null ? full.messages().size() : 0;
                            newEvents.add(new ExportEvent(Instant.now(), topicId, subject, count));
                            log.info("Auto-export: exported topic {} ({})", topicId, subject);
                        } catch (Exception ex) {
                            log.error("Auto-export: failed topic {}", topicId, ex);
                        }
                    }
                }
                topicAfter = topicPage.meta().has_next_page() ? topicPage.meta().end_cursor() : null;
            } while (topicAfter != null && enabled.get());
        } catch (Exception ex) {
            log.warn("Auto-export: could not fetch topics: {}", ex.getMessage());
        }

        synchronized (recentEvents) {
            for (int i = newEvents.size() - 1; i >= 0; i--) {
                recentEvents.addFirst(newEvents.get(i));
            }
            while (recentEvents.size() > MAX_RECENT_EVENTS) {
                recentEvents.removeLast();
            }
        }

        Instant lastExport = newEvents.isEmpty() ? currentStatus.get().lastExport() : Instant.now();
        currentStatus.set(new Status(enabled.get(), "idle", now, lastExport, List.copyOf(recentEvents)));
    }

    private void setPhase(String phase) {
        Status s = currentStatus.get();
        currentStatus.set(new Status(true, phase, s.lastCheck(), s.lastExport(), s.recentEvents()));
    }

    private void updateStatus(String phase) {
        Status s = currentStatus.get();
        currentStatus.set(new Status(enabled.get(), phase, s != null ? s.lastCheck() : null,
                s != null ? s.lastExport() : null, s != null ? s.recentEvents() : List.of()));
    }
}
