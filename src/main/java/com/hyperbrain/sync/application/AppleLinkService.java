package com.hyperbrain.sync.application;

import com.hyperbrain.sync.domain.model.AppleReminderRef;
import com.hyperbrain.sync.domain.model.AppleRouting;
import com.hyperbrain.sync.domain.model.CommandType;
import com.hyperbrain.sync.domain.model.CoreExecutable;
import com.hyperbrain.sync.domain.model.SyncMapping;
import com.hyperbrain.sync.domain.port.out.SyncMappingRepository;
import com.hyperbrain.sync.domain.port.out.UnlinkedExecutableRepository;
import com.hyperbrain.sync.domain.service.WriteCommandFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Links reminders that already exist in Apple with rows that were loaded from elsewhere, so that the
 * first sync recognises them instead of creating a duplicate. Only {@code sync_mappings} is written.
 * A link is made when exactly one reminder and exactly one row point at each other; anything doubtful is
 * reported and left alone.
 */
@Service
@ConditionalOnProperty(name = "app.features.sync.apple-link-tool.enabled", havingValue = "true")
public class AppleLinkService {

    private static final String EXTERNAL_SYSTEM = "APPLE";

    private final UnlinkedExecutableRepository executableRepo;
    private final SyncMappingRepository syncMappingRepo;
    private final AppleRouting routing;
    private final UUID defaultUserId;

    public AppleLinkService(
        UnlinkedExecutableRepository executableRepo,
        SyncMappingRepository syncMappingRepo,
        AppleRouting routing,
        @Value("${app.sync.default-user-id}") UUID defaultUserId
    ) {
        this.executableRepo = executableRepo;
        this.syncMappingRepo = syncMappingRepo;
        this.routing = routing;
        this.defaultUserId = defaultUserId;
    }

    /**
     * @param externalId the reminder
     * @param localId    the row it belongs to
     * @param title      the title both share
     */
    public record Link(String externalId, UUID localId, String title) {
    }

    /**
     * @param applied    whether the links were stored, or only proposed
     * @param linked     reminder-row pairs
     * @param ambiguous  titles with more than one candidate on either side
     * @param unmatched  titles of reminders in scope with no row; the first sync would import them
     * @param outOfScope reminders of lists the core ignores
     */
    public record Report(boolean applied, List<Link> linked, List<String> ambiguous,
                         List<String> unmatched, int outOfScope) {
    }

    /**
     * Matches reminders against the rows that have no Apple counterpart, by title and, when several
     * share it, by due instant.
     *
     * @param reminders every reminder Apple holds
     * @param apply     false to only report
     * @return the outcome
     */
    @Transactional
    public Report link(List<AppleReminderRef> reminders, boolean apply) {
        List<AppleReminderRef> inScope = reminders.stream()
            .filter(r -> routing.allows(CommandType.REMINDER, r.listName()))
            .filter(r -> syncMappingRepo
                .findByExternalSystemAndId(EXTERNAL_SYSTEM, r.externalId()).isEmpty())
            .toList();
        List<CoreExecutable> rows = executableRepo.findWithoutMapping(EXTERNAL_SYSTEM).stream()
            .filter(this::belongsToAReminderInScope)
            .toList();
        List<Link> linked = new ArrayList<>();
        List<String> ambiguous = new ArrayList<>();
        List<String> unmatched = new ArrayList<>();
        for (AppleReminderRef reminder : inScope) {
            List<CoreExecutable> candidates = candidates(reminder, rows);
            if (candidates.isEmpty()) {
                unmatched.add(reminder.title());
            } else if (candidates.size() > 1 || rivals(reminder, candidates.get(0), inScope, rows) > 1) {
                ambiguous.add(reminder.title());
            } else {
                linked.add(new Link(reminder.externalId(), candidates.get(0).id(), reminder.title()));
            }
        }
        if (apply) {
            linked.forEach(this::store);
        }
        return new Report(apply, linked, ambiguous, unmatched,
            (int) reminders.stream()
                .filter(r -> !routing.allows(CommandType.REMINDER, r.listName()))
                .count());
    }

    private boolean belongsToAReminderInScope(CoreExecutable row) {
        return WriteCommandFactory.commandTypeForExecutableType(row.type())
            .filter(kind -> kind == CommandType.REMINDER)
            .filter(kind -> routing.allows(kind,
                routing.destinationOf(kind, row.type(), row.sourceCalendar())))
            .isPresent();
    }

    private static List<CoreExecutable> candidates(AppleReminderRef reminder, List<CoreExecutable> rows) {
        List<CoreExecutable> sameTitle = rows.stream()
            .filter(row -> normalize(row.name()).equals(normalize(reminder.title())))
            .toList();
        if (sameTitle.size() < 2) {
            return sameTitle;
        }
        List<CoreExecutable> sameDue = sameTitle.stream()
            .filter(row -> sameInstant(row.startTime(), reminder.dueDate()))
            .toList();
        return sameDue.isEmpty() ? sameTitle : sameDue;
    }

    /** How many reminders would claim the same row. */
    private static long rivals(AppleReminderRef reminder, CoreExecutable row,
                               List<AppleReminderRef> reminders, List<CoreExecutable> rows) {
        return reminders.stream()
            .filter(other -> candidates(other, rows).equals(List.of(row)))
            .count();
    }

    private void store(Link link) {
        // No checksum: the first report from Apple changes nothing in the row and records its own.
        syncMappingRepo.insert(new SyncMapping(UUID.randomUUID(), defaultUserId, link.localId(),
            EXTERNAL_SYSTEM, link.externalId(), null, "SYNCED", OffsetDateTime.now()));
    }

    private static String normalize(String title) {
        return title == null ? "" : title.strip().toLowerCase(Locale.ROOT);
    }

    private static boolean sameInstant(OffsetDateTime a, OffsetDateTime b) {
        return a == null || b == null ? a == b : a.isEqual(b);
    }
}
