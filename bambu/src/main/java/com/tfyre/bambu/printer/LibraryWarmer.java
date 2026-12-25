package com.tfyre.bambu.printer;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Looks at the library folder once a minute, so that no page has to. The folder is a Windows one shared into the
 * container: every file looked at crosses into Windows, and when the disk is busy each one can take a noticeable time.
 */
@ApplicationScoped
public class LibraryWarmer {

    @Inject
    GcodeMappingQueuer queuer;
    @Inject
    LibraryFileInfo fileInfo;

    @Scheduled(every = "60s", delayed = "5s", identity = "library-warm", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void look() {
        fileInfo.warm(queuer.relistLibrary());
    }
}
