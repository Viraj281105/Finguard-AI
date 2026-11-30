package com.finguard.backend.ledger.transactions;

import com.finguard.backend.common.error.ApiException;
import com.finguard.backend.common.events.DomainEventEnvelope;
import com.finguard.backend.common.events.DomainEventEnvelope.CategoryReviewedPayload;
import com.finguard.backend.common.events.DomainEventEnvelope.LedgerPeriodChangedPayload;
import com.finguard.backend.common.events.OutboxEventService;
import com.finguard.backend.identity.domain.User;
import com.finguard.backend.ledger.transactions.Transaction.CategorySource;
import com.finguard.backend.ledger.transactions.Transaction.TransactionSource;
import com.finguard.backend.ledger.transactions.Transaction.TransactionType;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

@Service
public class TransactionService {

    /** Keeps {@code IN (...)} lists comfortably below database limits. */
    private static final int LOCK_CHUNK = 500;

    private final TransactionRepository transactionRepository;
    private final Clock clock;
    private final OutboxEventService outboxEvents;

    @org.springframework.beans.factory.annotation.Autowired
    public TransactionService(TransactionRepository transactionRepository, Clock clock, OutboxEventService outboxEvents) {
        this.transactionRepository = transactionRepository;
        this.clock = clock;
        this.outboxEvents = outboxEvents;
    }

    public TransactionService(TransactionRepository transactionRepository, Clock clock) {
        this(transactionRepository, clock, null);
    }

    @Transactional
    public Transaction create(TransactionRequest request, User user) {
        Transaction t = new Transaction();
        t.setUser(user);
        t.setDate(request.date() != null ? request.date() : LocalDate.now(clock));
        t.setSource(TransactionSource.MANUAL);
        validateDate(t.getDate());
        apply(t, request);
        // A category supplied by the person creating the transaction is their choice.
        if (request.category() != null && !request.category().isBlank()) {
            TransactionCategory cat = requireCategory(request.category());
            validateCategoryTypeCompatibility(cat, t.getType());
            t.assignUserCategory(cat);
        }
        Transaction saved = transactionRepository.save(t);
        publishPeriodChanged(user.getId(), saved.getId(), List.of(YearMonth.from(saved.getDate()).toString()), "MANUAL");
        return saved;
    }

    @Transactional(readOnly = true)
    public List<Transaction> getAll(User user) {
        return transactionRepository.findByUserIdOrderByDateDescCreatedAtDesc(user.getId());
    }

    @Transactional(readOnly = true)
    public Page<Transaction> list(
            User user,
            LocalDate from,
            LocalDate to,
            TransactionType type,
            String category,
            Boolean needsReview,
            Pageable pageable
    ) {
        TransactionCategory categoryFilter = category == null || category.isBlank() ? null : requireCategory(category);

        Specification<Transaction> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("user").get("id"), user.getId()));

            if (from != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("date"), from));
            }
            if (to != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("date"), to));
            }
            if (type != null) {
                predicates.add(cb.equal(root.get("type"), type));
            }
            if (categoryFilter == TransactionCategory.UNCATEGORIZED) {
                // "Uncategorised" means no category yet, or one the user explicitly left uncategorised.
                predicates.add(cb.or(
                        cb.isNull(root.get("category")),
                        cb.equal(root.get("category"), TransactionCategory.UNCATEGORIZED.name())));
            } else if (categoryFilter != null) {
                predicates.add(cb.equal(root.get("category"), categoryFilter.name()));
            }
            if (Boolean.TRUE.equals(needsReview)) {
                predicates.add(cb.isTrue(root.get("categoryNeedsReview")));
                predicates.add(root.get("categorySource").in(CategorySource.RULE, CategorySource.MODEL));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        return transactionRepository.findAll(spec, pageable);
    }

    @Transactional(readOnly = true)
    public Transaction getById(String id, User user) {
        return transactionRepository.findByIdAndUserId(id, user.getId())
                .orElseThrow(() -> ApiException.notFound("Transaction not found"));
    }

    /**
     * Full update. {@code category}: absent (null) keeps the current category; blank clears it;
     * any other value is validated and recorded as the user's choice.
     */
    @Transactional
    public Transaction update(String id, TransactionRequest request, User user) {
        Transaction t = getById(id, user);
        LocalDate previousDate = t.getDate();
        String previousCategory = t.getCategory();
        CategorySource previousSource = t.getCategorySource();
        String previousRule = t.getCategoryRule();
        String previousModelVersion = t.getCategoryModelVersion();

        if (request.date() != null) {
            validateDate(request.date());
            t.setDate(request.date());
        }
        apply(t, request);
        boolean categoryTouched = false;
        if (request.category() != null) {
            categoryTouched = true;
            if (request.category().isBlank()) {
                t.clearCategory();
            } else {
                TransactionCategory cat = requireCategory(request.category());
                validateCategoryTypeCompatibility(cat, t.getType());
                t.assignUserCategory(cat);
            }
        } else if (t.getCategory() != null && !t.getCategory().isBlank()) {
            TransactionCategory existingCat = requireCategory(t.getCategory());
            validateCategoryTypeCompatibility(existingCat, t.getType());
        }
        Transaction saved = transactionRepository.save(t);
        Set<String> months = new TreeSet<>();
        if (previousDate != null) {
            months.add(YearMonth.from(previousDate).toString());
        }
        if (saved.getDate() != null) {
            months.add(YearMonth.from(saved.getDate()).toString());
        }
        publishPeriodChanged(user.getId(), saved.getId(), List.copyOf(months), "MANUAL");
        if (categoryTouched) {
            publishCategoryReviewed(user.getId(), saved.getId(), previousCategory, saved.getCategory(),
                    previousSource, previousRule, previousModelVersion);
        }
        return saved;
    }

    /** A person's correction. It is authoritative: automation never replaces it. */
    @Transactional
    public Transaction setUserCategory(String id, String category, User user) {
        Transaction t = getById(id, user);
        String previousCategory = t.getCategory();
        CategorySource previousSource = t.getCategorySource();
        String previousRule = t.getCategoryRule();
        String previousModelVersion = t.getCategoryModelVersion();

        TransactionCategory cat = requireCategory(category);
        validateCategoryTypeCompatibility(cat, t.getType());
        t.assignUserCategory(cat);
        Transaction saved = transactionRepository.save(t);
        publishCategoryReviewed(user.getId(), saved.getId(), previousCategory, saved.getCategory(),
                previousSource, previousRule, previousModelVersion);
        if (saved.getDate() != null) {
            publishPeriodChanged(user.getId(), saved.getId(), List.of(YearMonth.from(saved.getDate()).toString()), "CATEGORY");
        }
        return saved;
    }

    @Transactional
    public void delete(String id, User user) {
        Transaction existing = getById(id, user);
        String month = existing.getDate() != null ? YearMonth.from(existing.getDate()).toString() : null;
        transactionRepository.delete(existing);
        if (month != null) {
            publishPeriodChanged(user.getId(), id, List.of(month), "DELETE");
        }
    }

    /** Persists a batch atomically: either every transaction is saved or none is. Used by statement import. */
    @Transactional(timeout = 120) // bulk work: longer than the request budget (spring.transaction.default-timeout)
    public List<Transaction> saveAll(List<Transaction> transactions) {
        List<Transaction> saved = transactionRepository.saveAll(transactions);
        if (!saved.isEmpty()) {
            String userId = saved.getFirst().getUser().getId();
            String importJobId = saved.getFirst().getImportJobId() != null ? saved.getFirst().getImportJobId() : "batch";
            List<String> affectedMonths = saved.stream()
                    .map(Transaction::getDate)
                    .filter(Objects::nonNull)
                    .map(d -> YearMonth.from(d).toString())
                    .distinct()
                    .sorted()
                    .toList();
            publishPeriodChanged(userId, importJobId, affectedMonths, "IMPORT");
        }
        return saved;
    }

    @Transactional(readOnly = true)
    public Set<String> findExistingFingerprints(String userId, Collection<String> fingerprints) {
        if (fingerprints == null || fingerprints.isEmpty()) {
            return Set.of();
        }
        return transactionRepository.findExistingFingerprints(userId, fingerprints);
    }

    /** The user's transactions that have no category and have never been looked at, newest first. */
    @Transactional(readOnly = true)
    public List<Transaction> findUncategorised(String userId, int limit) {
        return transactionRepository.findByCategorySource(userId, CategorySource.NONE, PageRequest.of(0, limit));
    }

    @Transactional(readOnly = true)
    public long countUncategorised(String userId) {
        return transactionRepository.countByUserIdAndCategorySource(userId, CategorySource.NONE);
    }

    /**
     * Applies automatic categories, but only to transactions that still have no category. Each row is
     * locked and re-checked inside the transaction, so a category the user set after the prediction
     * was requested (or a concurrent correction) is never overwritten.
     *
     * @return how many transactions actually received a category
     */
    @Transactional(timeout = 120) // bulk work
    public int applyAutomaticCategories(String userId, Map<String, AutomaticCategory> byTransactionId) {
        if (byTransactionId == null || byTransactionId.isEmpty()) {
            return 0;
        }
        List<String> ids = List.copyOf(byTransactionId.keySet());
        LocalDateTime now = LocalDateTime.now();
        int applied = 0;
        Set<String> changedMonths = new TreeSet<>();
        for (int from = 0; from < ids.size(); from += LOCK_CHUNK) {
            List<String> chunk = ids.subList(from, Math.min(from + LOCK_CHUNK, ids.size()));
            for (Transaction t : transactionRepository.lockByCategorySource(userId, chunk, CategorySource.NONE)) {
                AutomaticCategory auto = byTransactionId.get(t.getId());
                if (auto == null || !auto.category().allowedFor(t.getType())) {
                    continue;
                }
                t.setCategory(auto.category().name());
                t.setCategorySource(auto.source());
                t.setCategoryConfidence(auto.confidence());
                t.setCategoryConfidenceCalibrated(auto.confidenceCalibrated());
                t.setCategoryModelVersion(auto.modelVersion());
                t.setCategoryRule(auto.rule());
                t.setCategoryNeedsReview(auto.needsReview());
                t.setCategoryUpdatedAt(now);
                applied++;
                changedMonths.add(YearMonth.from(t.getDate()).toString());
            }
        }
        // A category decides whether a row counts as spending, so the months' figures changed.
        publishPeriodChanged(userId, "categorisation", List.copyOf(changedMonths), "CATEGORY");
        return applied;
    }

    private void apply(Transaction t, TransactionRequest request) {
        t.setTitle(request.title());
        t.setAmount(request.amount());
        t.setType(request.type());
        t.setNote(request.note());
    }

    private static TransactionCategory requireCategory(String value) {
        return TransactionCategory.parse(value).orElseThrow(() -> ApiException.badRequest(
                "Unknown category '" + abbreviate(value) + "'. Valid categories: " + validIds()));
    }

    private static String validIds() {
        return Arrays.stream(TransactionCategory.values()).map(Enum::name).collect(Collectors.joining(", "));
    }

    private static void validateCategoryTypeCompatibility(TransactionCategory category, TransactionType type) {
        if (!category.allowedFor(type)) {
            throw ApiException.badRequest("Category '" + category.name() + "' is not compatible with transaction type " + type);
        }
    }

    private void validateDate(LocalDate date) {
        if (date != null) {
            LocalDate earliest = LocalDate.of(1990, 1, 1);
            LocalDate latest = LocalDate.now(clock).plusDays(1);
            if (date.isBefore(earliest) || date.isAfter(latest)) {
                throw ApiException.badRequest("Transaction date " + date + " is outside the plausible range (1990 to today)");
            }
        }
    }

    private static String abbreviate(String value) {
        String trimmed = value.trim();
        return trimmed.length() > 40 ? trimmed.substring(0, 40) + "…" : trimmed;
    }

    private void publishPeriodChanged(String userId, String subjectId, List<String> affectedMonths, String cause) {
        if (outboxEvents == null || affectedMonths.isEmpty()) {
            return;
        }
        outboxEvents.publish(
                "ledger",
                userId,
                DomainEventEnvelope.TYPE_LEDGER_PERIOD_CHANGED,
                "finguard-backend/ledger",
                "ledger/" + subjectId,
                userId,
                new LedgerPeriodChangedPayload(affectedMonths, cause)
        );
    }

    private void publishCategoryReviewed(
            String userId,
            String transactionId,
            String previousCategory,
            String newCategory,
            CategorySource previousSource,
            String ruleId,
            String modelVersion
    ) {
        if (outboxEvents == null) {
            return;
        }
        String decision;
        if (newCategory == null || newCategory.isBlank()) {
            decision = "CLEARED";
        } else if (Objects.equals(previousCategory, newCategory)) {
            decision = "CONFIRMED";
        } else {
            decision = "CHANGED";
        }
        outboxEvents.publish(
                "transaction",
                transactionId,
                DomainEventEnvelope.TYPE_CATEGORY_REVIEWED,
                "finguard-backend/ledger",
                "transaction/" + transactionId,
                userId,
                new CategoryReviewedPayload(
                        transactionId,
                        decision,
                        previousCategory,
                        newCategory,
                        previousSource != null ? previousSource.name() : CategorySource.NONE.name(),
                        ruleId,
                        modelVersion
                )
        );
    }
}
