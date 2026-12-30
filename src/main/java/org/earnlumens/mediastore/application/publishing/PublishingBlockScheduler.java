package org.earnlumens.mediastore.application.publishing;

import org.earnlumens.mediastore.domain.publishing.model.PublishingBlock;
import org.earnlumens.mediastore.domain.publishing.model.PublishingBlockStatus;
import org.earnlumens.mediastore.domain.publishing.model.PublishingQueueItem;
import org.earnlumens.mediastore.domain.publishing.model.PublishingQueueItemStatus;
import org.earnlumens.mediastore.domain.publishing.repository.PublishingBlockRepository;
import org.earnlumens.mediastore.domain.publishing.repository.PublishingQueueItemRepository;
import org.earnlumens.mediastore.infrastructure.lock.DistributedLockService;
import org.earnlumens.mediastore.infrastructure.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Drives the publishing-block lifecycle across all tenants and spaces.
 *
 * <p><b>Lock phase</b> (requirement 9): 60 s before {@code publishAt} the
 * block transitions OPEN → LOCKED, the in-block order (priority fees, ties by
 * who reached the value first, then arrival) is frozen into
 * {@code lockedPosition} and items become unmodifiable.
 *
 * <p><b>Publish phase</b>: at {@code publishAt} every item of the block is released
 * into the space via its {@link SpacePublicationPort}, stamped with a
 * per-space publication timestamp that encodes the block order (position 1
 * gets the newest timestamp so it tops the newest-first feed). Finally the
 * block transitions LOCKED → PUBLISHED. Both phases are idempotent, so a
 * crash mid-publish is repaired on the next cycle.
 */
@Component
public class PublishingBlockScheduler {

    private static final Logger logger = LoggerFactory.getLogger(PublishingBlockScheduler.class);

    private static final int BATCH_LIMIT = 50;

    /** How often to look again at an item whose entity moderation is holding. */
    private static final Duration HELD_ITEM_PAUSE = Duration.ofMinutes(10);

    private final PublishingBlockRepository blockRepository;
    private final PublishingQueueItemRepository itemRepository;
    private final PublishingQueueService queueService;
    private final DistributedLockService lockService;

    public PublishingBlockScheduler(PublishingBlockRepository blockRepository,
                                    PublishingQueueItemRepository itemRepository,
                                    PublishingQueueService queueService,
                                    DistributedLockService lockService) {
        this.blockRepository = blockRepository;
        this.itemRepository = itemRepository;
        this.queueService = queueService;
        this.lockService = lockService;
    }

    @Scheduled(fixedDelayString = "${mediastore.publishing.scheduler-interval-ms:5000}",
               initialDelayString = "${mediastore.publishing.scheduler-interval-ms:5000}")
    public void run() {
        if (!lockService.tryAcquire("publishing-block-scheduler", Duration.ofSeconds(4))) {
            return; // another instance is running this cycle
        }
        runCycle();
    }

    /** The cycle itself. Safe to run at the same time in several instances: every step is a CAS or idempotent. */
    public void runCycle() {
        TenantContext.runWithoutTenant(() -> {
            try {
                LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
                lockDueBlocks(now);
                publishDueBlocks(now);
            } catch (Exception e) {
                logger.error("Publishing block scheduler cycle failed: {}", e.getMessage(), e);
            }
        });
    }

    private void lockDueBlocks(LocalDateTime now) {
        for (PublishingBlock block : blockRepository.findBlocksToLock(now, BATCH_LIMIT)) {
            Optional<PublishingBlock> locked = blockRepository.tryTransitionStatus(
                    block.getTenantId(), block.getId(),
                    PublishingBlockStatus.OPEN, PublishingBlockStatus.LOCKED);
            if (locked.isEmpty()) {
                continue; // raced with another transition
            }
            // Freeze the order: rank all QUEUED items and stamp positions.
            List<PublishingQueueItem> queued = itemRepository.findByBlockIdAndStatus(
                            block.getTenantId(), block.getId(), PublishingQueueItemStatus.QUEUED)
                    .stream()
                    .sorted(PublishingQueueService.BLOCK_ORDER)
                    .toList();
            int position = 1;
            for (PublishingQueueItem item : queued) {
                itemRepository.tryLock(block.getTenantId(), item.getId(), position++);
            }
            logger.info("[PublishingBlock] Locked block seq {} of space {} ({} item(s), tenant {})",
                    block.getSequence(), block.getSpaceId(), queued.size(), block.getTenantId());
        }
    }

    private void publishDueBlocks(LocalDateTime now) {
        blockRepository.findBlocksToPublish(now, BATCH_LIMIT).forEach(this::publish);
        // An item may outlive its block: whoever was adding it was stopped between
        // reserving the place and taking it, or moderation was holding its entity.
        itemRepository.findUnreleased(now, BATCH_LIMIT).stream()
                .collect(Collectors.toMap(PublishingQueueItem::getBlockId, PublishingQueueItem::getTenantId, (a, b) -> a))
                .entrySet().stream()
                .map(block -> blockRepository.findByTenantIdAndId(block.getValue(), block.getKey()))
                .flatMap(Optional::stream)
                .filter(block -> block.getStatus() == PublishingBlockStatus.PUBLISHED)
                .forEach(this::publish);
    }

    private void publish(PublishingBlock block) {
        // The QUEUED ones too: added, or left without freezing, while the block was being locked.
        List<PublishingQueueItem> waiting = itemRepository.findByBlockIdAndStatusIn(block.getTenantId(), block.getId(),
                        List.of(PublishingQueueItemStatus.QUEUED, PublishingQueueItemStatus.LOCKED))
                // Ranked again: a fee paid before the lock may have been confirmed after it.
                .stream().sorted(PublishingQueueService.BLOCK_ORDER).toList();
        // One that comes after its block was published goes on top, instead of where it would be by now.
        LocalDateTime publishAt = block.getStatus() == PublishingBlockStatus.PUBLISHED
                ? LocalDateTime.now(ZoneOffset.UTC) : block.getPublishAt();
        int total = waiting.size();
        int position = 1;
        boolean allDone = true;
        for (PublishingQueueItem item : waiting) {
            try {
                releaseItem(item, PublishingQueueService.positionTimestamp(publishAt, position++, total));
            } catch (Exception e) {
                // Keep the block LOCKED so the next cycle retries this item.
                allDone = false;
                logger.error("[PublishingBlock] Failed to release item {} of block {}: {}",
                        item.getId(), block.getId(), e.getMessage(), e);
            }
        }
        if (allDone) {
            queueService.reorderPublished(block); // with the items released in an earlier cycle, if any
            blockRepository.tryTransitionStatus(block.getTenantId(), block.getId(),
                    PublishingBlockStatus.LOCKED, PublishingBlockStatus.PUBLISHED);
            logger.info("[PublishingBlock] Published block seq {} of space {} ({} item(s), tenant {})",
                    block.getSequence(), block.getSpaceId(), total, block.getTenantId());
        }
    }

    /**
     * Releases one item into its space, with the per-space timestamp of its
     * position in the block.
     */
    private void releaseItem(PublishingQueueItem item, LocalDateTime spacePublishedAt) {
        String tenantId = item.getTenantId();
        SpacePublicationPort port = queueService.portFor(item.getEntityType());
        boolean published = port.publishToSpace(tenantId, item.getEntityId(), item.getSpaceId(), spacePublishedAt);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (published) {
            itemRepository.tryMarkPublished(tenantId, item.getId(), now);
        } else if (!port.isWithdrawn(tenantId, item.getEntityId())) {
            // Held by moderation, not by its owner, who may have paid for this
            // place: it keeps it, and the block goes on without it.
            itemRepository.postpone(tenantId, item.getId(), now.plus(HELD_ITEM_PAUSE));
            logger.info("[PublishingBlock] Item {} waits for entity {} to be publishable again",
                    item.getId(), item.getEntityId());
        } else {
            // Withdrawn by its owner (deleted/archived meanwhile) —
            // discard the item; the slot is spent (payments are irreversible).
            itemRepository.tryMarkDiscarded(tenantId, item.getId(), now);
            logger.info("[PublishingBlock] Discarded item {} (entity {} withdrawn)",
                    item.getId(), item.getEntityId());
        }
    }
}
