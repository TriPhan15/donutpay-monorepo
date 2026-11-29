package vn.edu.huit.finance.core.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.huit.finance.core.Dto.AppDashboardResponseDto;
import vn.edu.huit.finance.core.Dto.PopularVendorResponseDto;
import vn.edu.huit.finance.core.Dto.TransactionChangedEvent;
import vn.edu.huit.finance.core.Dto.TransactionFilterRequestDto;
import vn.edu.huit.finance.core.Dto.TransactionRequestDto;
import vn.edu.huit.finance.core.Dto.TransactionResponseDto;
import vn.edu.huit.finance.core.Dto.TransactionUpdateRequestDto;
import vn.edu.huit.finance.core.Entity.AuditAction;
import vn.edu.huit.finance.core.Entity.Category;
import vn.edu.huit.finance.core.Entity.NotificationType;
import vn.edu.huit.finance.core.Entity.Receipt;
import vn.edu.huit.finance.core.Entity.ReceiptStatus;
import vn.edu.huit.finance.core.Entity.Transaction;
import vn.edu.huit.finance.core.Entity.TransactionSource;
import vn.edu.huit.finance.core.Entity.TransactionSortField;
import vn.edu.huit.finance.core.Entity.User;
import vn.edu.huit.finance.core.Exception.DuplicateReceiptException;
import vn.edu.huit.finance.core.Exception.InsufficientBalanceException;
import vn.edu.huit.finance.core.Exception.InvalidRequestException;
import vn.edu.huit.finance.core.Exception.ReceiptConflictException;
import vn.edu.huit.finance.core.Exception.ReceiptNotFoundException;
import vn.edu.huit.finance.core.Exception.SavingsLedgerException;
import vn.edu.huit.finance.core.Exception.TransactionAccessDeniedException;
import vn.edu.huit.finance.core.Exception.TransactionNotFoundException;
import vn.edu.huit.finance.core.Exception.UserNotFoundException;
import vn.edu.huit.finance.core.Repository.*;
import vn.edu.huit.finance.core.Security.CurrentUserProvider;
import vn.edu.huit.finance.core.Service.Audit.AuditActor;
import vn.edu.huit.finance.core.Service.Audit.AuditEntry;
import vn.edu.huit.finance.core.Service.Backup.MongoStandbyFailoverService;
import vn.edu.huit.finance.core.Service.Backup.MongoStandbyReadService;
import vn.edu.huit.finance.core.Service.Cache.StatisticsChange;
import vn.edu.huit.finance.core.Service.Cache.StatisticsChangedEvent;
import vn.edu.huit.finance.core.Util.DateBounds;
import vn.edu.huit.finance.core.Util.ReceiptReviewMessages;
import vn.edu.huit.finance.core.Util.SavingsContributions;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Transactions and the wallet they move. Every method that changes a transaction changes User.walletBalance in the same
 * database transaction, so a failure anywhere leaves both untouched; the budget notifications that a new, edited or
 * reconciled expense raises (BudgetAlertService) are written in that same transaction. Methods without a user id take the
 * owner from the SecurityContext (through CurrentUserProvider) and scope every lookup to that owner; the ones that do take
 * an id (createTransaction for the payment webhook, the *Of methods for administrators) trust their caller to have checked
 * it, and so does approveReceipt, which is for administrators too. Every write also names what it changed for the cached
 * statistics (StatisticsChangedEvent), and the stale entries are evicted once its transaction has committed.
 * <p>
 * Every change is recorded in action_logs inside its own database transaction (AuditLogService.record): the row names the
 * caller (an administrator for an approval, the system for the payment webhook) and the transaction or receipt, and
 * commits or rolls back with the change. Descriptions carry ids, statuses and the amounts that moved the wallet, never a
 * note, the AI's answer or anything else the client wrote.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class TransactionService {

    /** Below this a wallet runs low: a checkout warns its owner, and the admin dashboard lists the user. */
    public static final BigDecimal LOW_BALANCE_THRESHOLD = new BigDecimal("50000");

    private static final String KEY_TRANSACTION_ID = "transactionId";
    private static final String KEY_FINAL_AMOUNT = "finalAmount";
    private static final String KEY_REMAINING_BALANCE = "remainingBalance";
    private static final String KEY_WARNING = "warning";

    private static final String MSG_LOW_BALANCE = "CẢNH BÁO: Số dư ví của bạn sắp cạn kiệt (Dưới 50,000 VNĐ)!";
    private static final String MSG_SAVINGS_MANAGED_BY_GOAL = "Khoản góp tiết kiệm được quản lý trong mục Mục tiêu tiết kiệm. Hãy góp thêm hoặc xóa mục tiêu ở đó.";
    private static final String MSG_INSUFFICIENT_BALANCE = "GIAO DỊCH THẤT BẠI: Số dư ví không đủ!";
    private static final String MSG_DELETE_WOULD_OVERDRAW = "Không thể xóa khoản thu này: số dư ví hiện tại không đủ để hoàn lại số tiền đã cộng.";
    private static final String MSG_TRANSACTION_NOT_FOUND = "Không tìm thấy giao dịch";
    private static final String MSG_TRANSACTION_FORBIDDEN = "Bạn không có quyền thao tác trên giao dịch này";
    private static final String MSG_RECEIPT_NOT_FOUND = "Không tìm thấy hóa đơn";
    private static final String MSG_RECEIPT_NOT_PENDING = "Chỉ có thể hủy hóa đơn đang ở trạng thái Chờ xử lý";
    private static final String MSG_RECEIPT_UNLINKED = "Hóa đơn chưa gắn với giao dịch nào nên không thể xác nhận";
    private static final String MSG_RECEIPT_CANCELED = "Hóa đơn đã bị hủy nên không thể xác nhận";
    private static final String MSG_RECEIPT_NOT_APPROVABLE = "Hóa đơn đang ở trạng thái không thể xác nhận";
    private static final String MSG_RECEIPT_NO_TOTAL = "Hóa đơn chưa có tổng tiền hợp lệ nên không thể đối soát";
    private static final String MSG_USER_NOT_FOUND = "Không tìm thấy người dùng";
    private static final String MSG_DUPLICATE_RECEIPT = "Hóa đơn này có vẻ đã được lưu trước đó";
    private static final String MSG_FUTURE_DATE = "Ngày giao dịch không được ở tương lai.";
    private static final String MSG_DATE_TOO_EARLY = "Ngày giao dịch không được trước ngày " + DateBounds.EARLIEST_DATE_TEXT + ".";

    /** How far past the server's now a transaction date may be (time zones, a phone clock a little ahead). */
    static final Duration FUTURE_DATE_TOLERANCE = Duration.ofDays(1);

    /** Accents (combining marks once decomposed) and anything that is not a letter or a digit, for comparing sellers. */
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NOT_LETTER_OR_DIGIT = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final String VIETNAMESE_D = "đ";
    private static final String LATIN_D = "d";

    private static final String AUDIT_EXPENSE = "chi";
    private static final String AUDIT_INCOME = "thu";
    private static final String AUDIT_CREATED = "Tạo giao dịch %s %s VNĐ, danh mục #%d, của người dùng #%d%s";
    private static final String AUDIT_CREATED_WITH_RECEIPT = ", kèm hóa đơn";
    private static final String AUDIT_UPDATED = "Sửa giao dịch: %s";
    private static final String AUDIT_CHANGE_AMOUNT = "số tiền %s → %s VNĐ";
    private static final String AUDIT_CHANGE_DIRECTION = "loại %s → %s";
    private static final String AUDIT_CHANGE_CATEGORY = "danh mục #%d → #%d";
    private static final String AUDIT_CHANGE_NOTE = "ghi chú";
    private static final String AUDIT_CHANGE_RATING = "đánh giá trải nghiệm";
    private static final String AUDIT_CHANGE_REVIEW_NOTE = "ghi chú đánh giá";
    private static final String AUDIT_CHANGE_DATE = "ngày giao dịch";
    private static final String AUDIT_CHANGE_PAYMENT_METHOD = "phương thức thanh toán";
    private static final String AUDIT_NO_CHANGE = "không có trường nào thay đổi";
    private static final String AUDIT_WALLET_CHANGE = "; ví %s%s VNĐ";
    private static final String AUDIT_DELETED = "Xóa giao dịch %s %s VNĐ, danh mục #%d; ví %s%s VNĐ";
    private static final String AUDIT_RECEIPT_CANCELED = "Hủy hóa đơn: %s → %s";
    private static final String AUDIT_RECEIPT_APPROVED = "Duyệt hóa đơn của giao dịch #%d (người dùng #%d): %s → %s, tổng tiền %s VNĐ";
    private static final String AUDIT_RECONCILED = "Đối soát theo hóa đơn #%d đã duyệt: số tiền %s → %s VNĐ; ví %s%s VNĐ";
    private static final String PLUS = "+";

    private final ReceiptRepository receiptRepo;
    private final TransactionRepository transactionRepo;
    private final UserRepository userRepo;
    private final SavingGoalRepository savingGoalRepository;
    private final CategoryService categoryService;
    private final vn.edu.huit.finance.core.Service.AuditLogService auditLogService;
    private final CurrentUserProvider currentUserProvider;
    private final ReceiptProcessingService receiptProcessingService;
    private final BudgetAlertService budgetAlertService;
    private final NotificationService notificationService;
    private final UserStatisticsService userStatisticsService;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectProvider<MongoStandbyFailoverService> failoverServiceProvider;
    private final ObjectProvider<MongoStandbyReadService> standbyReadServiceProvider;
    private final EntityManager entityManager;

    // Not injected: production uses the system clock; tests replace it to control "now".
    private Clock clock = Clock.systemDefaultZone();

    public TransactionService() {
        this(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private MongoStandbyFailoverService failoverService() {
        return failoverServiceProvider != null ? failoverServiceProvider.getIfAvailable() : null;
    }

    private MongoStandbyReadService standbyReadService() {
        return standbyReadServiceProvider != null ? standbyReadServiceProvider.getIfAvailable() : null;
    }

    /**
     * Records one transaction and moves the owner's wallet by its amount, all or nothing. A request that carries a client
     * id is idempotent: the first one with a given id (per user) creates the transaction, and every later one is answered
     * with that same transaction, without the wallet, the budget alerts, the receipt or the audit log being touched again,
     * whatever the rest of its body says. The wallet row is locked before the id is looked up, so two requests that arrive
     * together (a double tap, a retry while the first attempt is still running) run one after the other and the second
     * one finds what the first one committed; the unique key on user and client id backs that up in the database.
     * <p>
     * For a caller without a signed-in user (the payment webhook): its audit rows name the system as the actor.
     */
    @Transactional
    public Map<String, Object> createTransaction(TransactionRequestDto request, Long userId) {
        return create(request, userId, AuditActor.system(), false, TransactionSource.NORMAL);
    }

    /**
     * Records money moved between the main wallet and a linked e-wallet (the payment webhook): the wallet moves exactly as
     * for {@link #createTransaction}, but the row is marked WALLET_TRANSFER, so it is neither income nor spending in any
     * total, budget alert or ranking. The source is fixed here, never read from a request.
     */
    @Transactional
    public Map<String, Object> recordWalletTransfer(TransactionRequestDto request, Long userId) {
        return create(request, userId, AuditActor.system(), false, TransactionSource.WALLET_TRANSFER);
    }

    /** Same as {@link #createTransaction} for the signed-in caller. Transactional itself, because it calls that method directly. */
    @Transactional
    public Map<String, Object> createMyTransaction(TransactionRequestDto request) {
        User caller = currentUserProvider.getCurrentUser();
        return create(request, caller.getId(), AuditActor.of(caller), false, TransactionSource.NORMAL);
    }

    /**
     * Same as {@link #createMyTransaction} but may use the "Tiết kiệm" category. Only SavingGoalService calls it, so a
     * savings movement always goes together with the goal's amount; the generic checkout refuses that category. It also
     * records the refund of a deleted goal (an income in "Thu khác" for the amount the goal held), so the wallet gets
     * that money back in the same database transaction as the delete.
     */
    @Transactional
    public Map<String, Object> recordSavingsMovement(TransactionRequestDto request) {
        return recordSavingsMovement(request, TransactionSource.NORMAL);
    }

    /**
     * {@link #recordSavingsMovement(TransactionRequestDto)} with the source of the row: GOAL_REFUND for the refund of a
     * deleted goal, so that income totals can leave it out. Never taken from a request.
     */
    @Transactional
    public Map<String, Object> recordSavingsMovement(TransactionRequestDto request, TransactionSource source) {
        User caller = currentUserProvider.getCurrentUser();
        return create(request, caller.getId(), AuditActor.of(caller), true, source);
    }

    /**
     * The checkout itself. A replay of an id already recorded writes no audit row: it changes nothing. Otherwise the rows
     * (the transaction; the receipt and the AI's reading when one came with it; a category created by name) commit with it.
     */
    private Map<String, Object> create(TransactionRequestDto request, Long userId, AuditActor actor, boolean savingsAllowed,
                                       TransactionSource source) {
        User user = userRepo.findById(userId)
                .orElseThrow(() -> new UserNotFoundException(MSG_USER_NOT_FOUND));

        // Luôn khóa ví trước khi đọc số dư (có hay không có clientId), để hai lần ghi đồng thời không ghi đè số dư của nhau.
        user = lockWallet(user);
        String clientId = normalizeClientId(request.getClientId());
        if (clientId != null) {
            Optional<Transaction> original = transactionRepo.findByUserIdAndClientId(userId, clientId);
            if (original.isPresent()) {
                log.info("Duplicate checkout answered with the original transaction, userId={}, transactionId={}",
                        userId, original.get().getId());
                return checkoutResponse(original.get(), user);
            }
        }
        // After the replay lookup: a retry of a checkout already recorded is still answered with the original.
        refuseOutOfRangeDate(request.getTransactionDate(), userId);

        Category category = resolveCategory(request.getCategoryId(), request.getCategoryName(), request.isExpense(), user, actor);
        if (!savingsAllowed && SavingsContributions.isSavingsCategory(category)) {
            // Ví đã được khóa nhưng chưa ghi gì: rollback là đủ.
            log.warn("Generic checkout in the savings category refused, userId={}", userId);
            throw new SavingsLedgerException(MSG_SAVINGS_MANAGED_BY_GOAL);
        }

        BigDecimal finalAmount = request.getAmount();

        moveWallet(user, signedAmount(finalAmount, request.isExpense()));

        Transaction transaction = new Transaction();
        transaction.setAmount(finalAmount);
        transaction.setNote(request.getNote());
        if (request.isExpense()) {
            transaction.setRating(request.getRating());
            transaction.setReviewNote(normalizeOptionalText(request.getReviewNote()));
        }
        transaction.setLocation(request.getLocation());
        transaction.setPaymentMethod(request.getPaymentMethod());

        transaction.setTransactionDate(request.getTransactionDate());
        transaction.setExpense(request.isExpense());
        transaction.setClientId(clientId);
        transaction.setSource(source);

        transaction.setUser(user);
        transaction.setCategory(category);
        transaction.setCategoryName(category.getName());

        if (request.getAdditionalImages() != null && !request.getAdditionalImages().isEmpty()) {
            try {
                String imagesJson = new ObjectMapper().writeValueAsString(request.getAdditionalImages());
                transaction.setAdditionalImages(imagesJson);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Additional images could not be written as JSON", e);
            }
        }

        if (request.getRawReceiptData() != null && !request.getRawReceiptData().isBlank()) {
            receiptProcessingService.attachReceipt(transaction, request.getRawReceiptData(), request.getImageUrl());
            // After the receipt is built: its timestamp and seller are what a second scan of the same paper would repeat.
            // Under the wallet lock, so two scans saved at the same time cannot both pass.
            if (!Boolean.TRUE.equals(request.getAllowDuplicate())) {
                refuseDuplicateReceipt(transaction, userId);
            }
        }

        transactionRepo.save(transaction);
        budgetAlertService.notifyAfterCreate(transaction);
        eventPublisher.publishEvent(StatisticsChangedEvent.of(StatisticsChange.TRANSACTION_TOTALS, userId));
        eventPublisher.publishEvent(TransactionChangedEvent.upserted(transaction.getId(), userId,
                expenseMonthOf(transaction.isExpense(), transaction.getTransactionDate())));

        Receipt receipt = transaction.getReceipt();
        auditLogService.record(AuditEntry.of(AuditAction.TRANSACTION_CREATED, actor, transaction.getId(),
                String.format(AUDIT_CREATED, direction(transaction.isExpense()), finalAmount.toPlainString(),
                        category.getId(), userId, receipt != null ? AUDIT_CREATED_WITH_RECEIPT : "")));
        if (receipt != null) {
            receiptProcessingService.recordAttachedReceipt(receipt, actor);
        }

        return checkoutResponse(transaction, user);
    }

    /**
     * Changes the given fields of one of the caller's transactions and moves the wallet by the difference, all or nothing:
     * the wallet is written and flushed first and the transaction after it, so a failure of the second write is undone
     * by the rollback together with the first. The wallet row is locked while it is recalculated, so two edits made at
     * the same time cannot overwrite each other's balance.
     */
    @Transactional
    public TransactionResponseDto updateTransaction(Long transactionId, TransactionUpdateRequestDto request) {
        User caller = currentUserProvider.getCurrentUser();
        Transaction transaction = findOwnedTransaction(transactionId, caller.getId());
        refuseSavingsContribution(transaction, caller.getId());
        // Only a new date is checked: an older client sends the saved date back on every edit, and a row saved before
        // the range rule must still accept an amount-only edit.
        if (!Objects.equals(request.getTransactionDate(), transaction.getTransactionDate())) {
            refuseOutOfRangeDate(request.getTransactionDate(), caller.getId());
        }
        BigDecimal newAmount = request.getAmount() != null ? request.getAmount() : transaction.getAmount();
        boolean newExpense = request.getExpense() != null ? request.getExpense() : transaction.isExpense();
        AuditActor actor = AuditActor.of(caller);
        // Looked up before anything is written, so a request that is going to be rejected has not touched the wallet.
        Category newCategory = hasCategory(request)
                ? resolveCategory(request.getCategoryId(), request.getCategoryName(), newExpense, caller, actor)
                : null;
        if (SavingsContributions.isSavingsCategory(newCategory)) {
            log.warn("Moving a transaction into the savings category refused, userId={}, transactionId={}",
                    caller.getId(), transactionId);
            throw new SavingsLedgerException(MSG_SAVINGS_MANAGED_BY_GOAL);
        }

        // Khóa ví rồi mới đọc lại giao dịch: chênh lệch số dư phải tính từ số tiền mà request đồng thời (nếu có) đã commit,
        // không phải từ số tiền đọc được trước khi chờ khóa (giống approveReceipt). Khóa cả khi số tiền không đổi, vì lưu
        // giao dịch ghi lại mọi cột, kể cả số tiền.
        User owner = lockWallet(caller);
        transaction = reloadAfterWalletLock(transactionId, caller.getId());
        refuseSavingsContribution(transaction, caller.getId());
        newAmount = request.getAmount() != null ? request.getAmount() : transaction.getAmount();
        newExpense = request.getExpense() != null ? request.getExpense() : transaction.isExpense();
        // Taken before anything changes: the budget alert needs to know what this transaction counted for until now.
        BudgetAlertService.SpendingSnapshot spendingBefore = BudgetAlertService.SpendingSnapshot.of(transaction);
        Set<YearMonth> monthsBefore = expenseMonthOf(transaction.isExpense(), transaction.getTransactionDate());

        BigDecimal walletChange = signedAmount(newAmount, newExpense)
                .subtract(signedAmount(transaction.getAmount(), transaction.isExpense()));
        boolean dateChanges = request.getTransactionDate() != null
                && !request.getTransactionDate().equals(transaction.getTransactionDate());
        // Described before the entity changes: the row names what was there before and what is there now.
        String changes = describeChanges(transaction, request, newAmount, newExpense, newCategory, dateChanges);
        transaction.setUser(owner);
        if (walletChange.signum() != 0) {
            moveWallet(owner, walletChange);
        }

        transaction.setAmount(newAmount);
        transaction.setExpense(newExpense);
        if (newCategory != null) {
            transaction.setCategory(newCategory);
            transaction.setCategoryName(newCategory.getName());
        }
        if (request.getNote() != null) {
            transaction.setNote(request.getNote().isBlank() ? null : request.getNote().trim());
        }
        if (!newExpense) {
            transaction.setRating(null);
            transaction.setReviewNote(null);
        } else {
            if (Boolean.TRUE.equals(request.getClearRating())) {
                transaction.setRating(null);
            } else if (request.getRating() != null) {
                transaction.setRating(request.getRating());
            }
            if (request.getReviewNote() != null) {
                transaction.setReviewNote(request.getReviewNote().isBlank() ? null : request.getReviewNote().trim());
            }
        }
        if (request.getTransactionDate() != null) {
            transaction.setTransactionDate(request.getTransactionDate());
        }
        if (request.getLocation() != null) {
            transaction.setLocation(request.getLocation().isBlank() ? Transaction.DEFAULT_LOCATION : request.getLocation().trim());
        }
        if (request.getPaymentMethod() != null) {
            transaction.setPaymentMethod(request.getPaymentMethod().trim());
        }
        Transaction saved = transactionRepo.save(transaction);
        budgetAlertService.notifyAfterUpdate(saved, spendingBefore);
        // Amount and direction move the wallet and every total, the date moves the monthly counts; anything else only
        // shows on the owner's own dashboard.
        StatisticsChange change = walletChange.signum() != 0 || dateChanges
                ? StatisticsChange.TRANSACTION_TOTALS
                : StatisticsChange.TRANSACTION_DETAILS;
        eventPublisher.publishEvent(StatisticsChangedEvent.of(change, caller.getId()));
        // Amount, direction or date moved: the month it counted for before and the one it counts for now are both stale.
        Set<YearMonth> changedMonths = new HashSet<>();
        if (change == StatisticsChange.TRANSACTION_TOTALS) {
            changedMonths.addAll(monthsBefore);
            changedMonths.addAll(expenseMonthOf(saved.isExpense(), saved.getTransactionDate()));
        }
        eventPublisher.publishEvent(TransactionChangedEvent.upserted(saved.getId(), caller.getId(), changedMonths));
        auditLogService.record(AuditEntry.of(AuditAction.TRANSACTION_UPDATED, actor, transactionId,
                String.format(AUDIT_UPDATED, changes) + walletChangeText(walletChange)));

        log.info("Transaction updated, userId={}, transactionId={}, walletChange={}", caller.getId(), transactionId, walletChange);
        return TransactionResponseDto.from(saved);
    }

    /**
     * Deletes one of the caller's transactions and gives its effect back to the wallet, all or nothing. A savings
     * contribution is refused while its owner has any savings goal (the goal holds that money); without any goal it is a
     * row typed by hand before goals existed, and it is deleted like any other expense.
     */
    @Transactional
    public void deleteTransaction(Long transactionId) {
        User caller = currentUserProvider.getCurrentUser();
        Transaction transaction = findOwnedTransaction(transactionId, caller.getId());
        refuseProtectedSavingsContribution(transaction, caller.getId());
        // Như updateTransaction: khóa ví rồi đọc lại, để tiền hoàn lại là số tiền đã commit sau khi có khóa.
        User owner = lockWallet(caller);
        transaction = reloadAfterWalletLock(transactionId, caller.getId());
        refuseProtectedSavingsContribution(transaction, caller.getId());

        BigDecimal undo = signedAmount(transaction.getAmount(), transaction.isExpense()).negate();
        // Xóa một khoản thu sẽ trừ lại tiền khỏi ví: cùng quy tắc với thanh toán, số dư không được xuống dưới 0.
        moveWallet(owner, undo, MSG_DELETE_WOULD_OVERDRAW);
        transactionRepo.delete(transaction);
        eventPublisher.publishEvent(StatisticsChangedEvent.of(StatisticsChange.TRANSACTION_TOTALS, caller.getId()));
        eventPublisher.publishEvent(TransactionChangedEvent.deleted(transactionId, caller.getId(),
                expenseMonthOf(transaction.isExpense(), transaction.getTransactionDate())));
        auditLogService.record(AuditEntry.of(AuditAction.TRANSACTION_DELETED, AuditActor.of(caller), transactionId,
                String.format(AUDIT_DELETED, direction(transaction.isExpense()), transaction.getAmount().toPlainString(),
                        categoryIdOf(transaction), sign(undo), undo.toPlainString())));

        log.info("Transaction deleted, userId={}, transactionId={}, walletChange={}", caller.getId(), transactionId, undo);
    }

    /** Xóa: khoản góp tiết kiệm chỉ bị từ chối khi người dùng còn mục tiêu (mục tiêu đang giữ số tiền đó). */
    private void refuseProtectedSavingsContribution(Transaction transaction, Long userId) {
        if (SavingsContributions.isContribution(transaction) && savingGoalRepository.existsByUserId(userId)) {
            refuseSavingsContribution(transaction, userId);
        }
    }

    /** Khoản góp tiết kiệm chỉ đổi qua mục tiêu: sửa hay xóa ở đây sẽ làm ví lệch với số tiền của mục tiêu. */
    private void refuseSavingsContribution(Transaction transaction, Long userId) {
        if (SavingsContributions.isContribution(transaction)) {
            log.warn("Change of a savings contribution refused, userId={}, transactionId={}", userId, transaction.getId());
            throw new SavingsLedgerException(MSG_SAVINGS_MANAGED_BY_GOAL);
        }
    }

    @Transactional
    public void cancelMyReceipt(Long receiptId) {
        User caller = currentUserProvider.getCurrentUser();
        Long userId = caller.getId();
        Receipt receipt = receiptRepo.findById(receiptId).orElseThrow(() -> {
            log.warn("Receipt not found, userId={}, receiptId={}", userId, receiptId);
            return new ReceiptNotFoundException(MSG_RECEIPT_NOT_FOUND);
        });

        // The owner column decides (A7); a receipt without an owner (an old row) can only be handled by an administrator.
        Transaction owningTransaction = receipt.getTransaction();
        if (!userId.equals(receipt.ownerId())) {
            // Same answer as an unknown id, so an outsider cannot learn which receipt ids exist.
            log.warn("Receipt access denied, userId={}, receiptId={}", userId, receiptId);
            throw new ReceiptNotFoundException(MSG_RECEIPT_NOT_FOUND);
        }
        if (!ReceiptStatus.PENDING.matches(receipt.getStatus())) {
            throw new ReceiptConflictException(MSG_RECEIPT_NOT_PENDING);
        }

        String previousStatus = receipt.getStatus();
        receipt.moveTo(ReceiptStatus.CANCELED);
        receiptRepo.save(receipt);
        eventPublisher.publishEvent(StatisticsChangedEvent.of(StatisticsChange.RECEIPT_STATUS, userId));
        // The receipt status is part of the transaction's search document: the index reads it again after the commit.
        if (owningTransaction != null) {
            eventPublisher.publishEvent(TransactionChangedEvent.upserted(owningTransaction.getId(), userId, Set.of()));
        }
        auditLogService.record(AuditEntry.of(AuditAction.RECEIPT_CANCELED, AuditActor.of(caller), receiptId,
                String.format(AUDIT_RECEIPT_CANCELED, previousStatus, receipt.getStatus())));
        log.info("Receipt canceled, userId={}, receiptId={}", userId, receiptId);
    }

    /**
     * For administrators only (the caller of this method has to check that): verifies a receipt and makes the transaction
     * that carries it agree with it. The final total of the receipt (what the AI read, or what its owner sent through
     * feedback) becomes the amount of the transaction and the owner's wallet moves by the difference, all or nothing: the
     * wallet is locked and written first and the rows after it, so a failure of any write is undone together with the
     * others. The transaction and the receipt are read again once the wallet is locked, so two requests that approve the
     * same receipt at the same time move the wallet once, and approving a receipt again changes nothing. The approval is
     * recorded with the administrator who made it (RECEIPT_APPROVED), and a change of the amount as TRANSACTION_UPDATED of
     * the transaction it reconciled, both in this transaction. The owner of the receipt is told with a RECEIPT_PROCESSED
     * notification in the same transaction.
     */
    @Transactional
    public void approveReceipt(Long receiptId) {
        Receipt receipt = receiptRepo.findDetailedById(receiptId).orElseThrow(() -> {
            log.warn("Receipt not found for approval, receiptId={}", receiptId);
            return new ReceiptNotFoundException(MSG_RECEIPT_NOT_FOUND);
        });
        Transaction transaction = receipt.getTransaction();
        if (transaction == null) {
            log.warn("Receipt approval refused, no transaction is linked, receiptId={}", receiptId);
            throw new ReceiptConflictException(MSG_RECEIPT_UNLINKED);
        }

        User owner = lockWallet(transaction.getUser());
        // What another request committed while this one waited for the lock (its own approval, a cancellation) counts:
        // the refresh also reloads the receipt, which the transaction cascades to.
        entityManager.refresh(transaction);
        BigDecimal finalAmount = approvableTotal(receipt);

        BigDecimal previousAmount = transaction.getAmount();
        BudgetAlertService.SpendingSnapshot spendingBefore = BudgetAlertService.SpendingSnapshot.of(transaction);
        BigDecimal walletChange = signedAmount(finalAmount, transaction.isExpense())
                .subtract(signedAmount(previousAmount, transaction.isExpense()));

        transaction.setUser(owner);
        if (walletChange.signum() != 0) {
            moveWallet(owner, walletChange);
        }
        transaction.setAmount(finalAmount);
        String previousStatus = receipt.getStatus();
        receipt.moveTo(ReceiptStatus.APPROVED);
        Transaction saved = transactionRepo.save(transaction);
        receiptRepo.save(receipt);
        if (walletChange.signum() != 0) {
            budgetAlertService.notifyAfterUpdate(saved, spendingBefore);
        }
        // The owner of the receipt is told in this transaction, so a failed write above leaves no notification. A receipt
        // without an owner (an old row) has nobody to tell; approving again changes nothing and tells nobody again.
        if (receipt.getOwner() != null && !ReceiptStatus.APPROVED.matches(previousStatus)) {
            notificationService.create(receipt.getOwner(), NotificationType.RECEIPT_PROCESSED,
                    ReceiptReviewMessages.approved(receipt), saved.getId(), null, receiptId);
        }
        eventPublisher.publishEvent(StatisticsChangedEvent.of(walletChange.signum() != 0
                ? StatisticsChange.TRANSACTION_TOTALS
                : StatisticsChange.RECEIPT_STATUS, owner.getId()));
        // The amount is the only thing here that moves a monthly total; the status change alone only touches search.
        eventPublisher.publishEvent(TransactionChangedEvent.upserted(saved.getId(), owner.getId(), walletChange.signum() != 0
                ? expenseMonthOf(saved.isExpense(), saved.getTransactionDate())
                : Set.of()));
        // The administrator is the caller of this request, looked up when the rows are written.
        auditLogService.record(AuditEntry.of(AuditAction.RECEIPT_APPROVED, AuditActor.currentCaller(), receiptId,
                String.format(AUDIT_RECEIPT_APPROVED, saved.getId(), owner.getId(), previousStatus, receipt.getStatus(),
                        finalAmount.toPlainString())));
        if (walletChange.signum() != 0) {
            auditLogService.record(AuditEntry.of(AuditAction.TRANSACTION_UPDATED, AuditActor.currentCaller(), saved.getId(),
                    String.format(AUDIT_RECONCILED, receiptId, previousAmount.toPlainString(), finalAmount.toPlainString(),
                            sign(walletChange), walletChange.toPlainString())));
        }

        log.info("Receipt approved, receiptId={}, transactionId={}, userId={}, status={} -> {}, previousAmount={}, finalAmount={}, walletChange={}",
                receiptId, saved.getId(), owner.getId(), previousStatus, receipt.getStatus(), previousAmount, finalAmount, walletChange);
    }

    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public List<TransactionResponseDto> getMyTransactions() {
        Long userId = currentUserProvider.getCurrentUser().getId();
        MongoStandbyFailoverService failover = failoverService();
        MongoStandbyReadService standbyRead = standbyReadService();
        if (failover != null && standbyRead != null) {
            return failover.executeReadWithFallback(
                    () -> transactionRepo.findByUserIdOrderByTransactionDateDesc(userId).stream()
                            .map(TransactionResponseDto::from)
                            .toList(),
                    () -> standbyRead.getTransactionsByUser(userId),
                    "TransactionService.getMyTransactions"
            );
        }
        return transactionRepo.findByUserIdOrderByTransactionDateDesc(userId).stream()
                .map(TransactionResponseDto::from)
                .toList();
    }

    /** Searches the caller's own transactions; the sort field must be one of {@link TransactionSortField}. */
    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public List<TransactionResponseDto> filterMyTransactions(TransactionFilterRequestDto filter) {
        Long userId = currentUserProvider.getCurrentUser().getId();
        Sort.Direction direction = Sort.Direction.fromOptionalString(filter.getSortDirection()).orElse(Sort.Direction.DESC);
        Sort sort = Sort.by(direction, TransactionSortField.fromProperty(filter.getSortBy()).getProperty());

        MongoStandbyFailoverService failover = failoverService();
        MongoStandbyReadService standbyRead = standbyReadService();
        if (failover != null && standbyRead != null) {
            return failover.executeReadWithFallback(
                    () -> transactionRepo.filterTransactions(userId, filter.getCategoryId(), filter.getMinPrice(),
                                    filter.getMaxPrice(), filter.getVendorName(), sort).stream()
                            .map(TransactionResponseDto::from)
                            .toList(),
                    () -> standbyRead.filterTransactions(userId, filter),
                    "TransactionService.filterMyTransactions"
            );
        }

        return transactionRepo.filterTransactions(userId, filter.getCategoryId(), filter.getMinPrice(),
                        filter.getMaxPrice(), filter.getVendorName(), sort).stream()
                .map(TransactionResponseDto::from)
                .toList();
    }

    /** Cached per user in Redis: the id is the caller's, from the SecurityContext, so nobody reads another user's entry. */
    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public List<PopularVendorResponseDto> getMyPopularVendors() {
        return userStatisticsService.popularVendorsOf(currentUserProvider.getCurrentUser().getId());
    }

    /** Cached per user in Redis: the id is the caller's, from the SecurityContext, so nobody reads another user's entry. */
    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public AppDashboardResponseDto getMyDashboard() {
        return userStatisticsService.dashboardOf(currentUserProvider.getCurrentUser().getId());
    }

    /**
     * For administrators only (the caller of this method has to check that): the statistics of any user. The user is
     * looked up first, so an unknown or deleted user is a 404 even while an entry of theirs is still cached.
     */
    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public List<PopularVendorResponseDto> getPopularVendorsOf(Long userId) {
        requireExistingUser(userId);
        return userStatisticsService.popularVendorsOf(userId);
    }

    /** For administrators only (the caller of this method has to check that): the home page data of any user. */
    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public AppDashboardResponseDto getDashboardOf(Long userId) {
        requireExistingUser(userId);
        return userStatisticsService.dashboardOf(userId);
    }

    private void requireExistingUser(Long userId) {
        MongoStandbyFailoverService failover = failoverService();
        MongoStandbyReadService standbyRead = standbyReadService();
        boolean exists = (failover != null && standbyRead != null)
                ? failover.executeReadWithFallback(
                        () -> userRepo.existsById(userId),
                        () -> standbyRead.existsUserById(userId),
                        "TransactionService.requireExistingUser")
                : userRepo.existsById(userId);
        if (!exists) {
            log.warn("User not found for a statistics request, userId={}", userId);
            throw new UserNotFoundException(MSG_USER_NOT_FOUND);
        }
    }

    /**
     * The transaction as it is once the caller's wallet is locked: everything another request committed while this one
     * waited for the lock (an edit of the same transaction, or its deletion, which makes it a 404) is read again.
     */
    private Transaction reloadAfterWalletLock(Long transactionId, Long userId) {
        Transaction transaction = findOwnedTransaction(transactionId, userId);
        try {
            entityManager.refresh(transaction);
        } catch (EntityNotFoundException e) {
            log.warn("Transaction deleted while waiting for the wallet lock, userId={}, transactionId={}", userId, transactionId);
            throw new TransactionNotFoundException(MSG_TRANSACTION_NOT_FOUND);
        }
        return transaction;
    }

    /** A transaction that does not exist is a 404, one that exists but is somebody else's a 403. */
    private Transaction findOwnedTransaction(Long transactionId, Long userId) {
        Transaction transaction = transactionRepo.findDetailedById(transactionId).orElseThrow(() -> {
            log.warn("Transaction not found, userId={}, transactionId={}", userId, transactionId);
            return new TransactionNotFoundException(MSG_TRANSACTION_NOT_FOUND);
        });
        if (!transaction.getUser().getId().equals(userId)) {
            log.warn("Transaction access denied, userId={}, transactionId={}", userId, transactionId);
            throw new TransactionAccessDeniedException(MSG_TRANSACTION_FORBIDDEN);
        }
        return transaction;
    }

    /**
     * The total a receipt is approved with: the one it holds now (what the AI read, or what its owner corrected), positive
     * and plausible. A canceled receipt is not approved at all, and neither is one the lifecycle knows no move to APPROVED
     * for (it is being read, or its status is none the lifecycle knows).
     */
    private BigDecimal approvableTotal(Receipt receipt) {
        if (ReceiptStatus.CANCELED.matches(receipt.getStatus())) {
            log.warn("Receipt approval refused, the receipt is canceled, receiptId={}", receipt.getId());
            throw new ReceiptConflictException(MSG_RECEIPT_CANCELED);
        }
        if (!receipt.canMoveTo(ReceiptStatus.APPROVED)) {
            log.warn("Receipt approval refused, receiptId={}, status={}", receipt.getId(), receipt.getStatus());
            throw new ReceiptConflictException(MSG_RECEIPT_NOT_APPROVABLE);
        }
        BigDecimal total = OcrService.validTotal(receipt.getExtractedTotal());
        // A total that rounds to zero (0.004) passes the rule above but is no total either.
        if (total == null || total.signum() <= 0) {
            log.warn("Receipt approval refused, the receipt has no usable total, receiptId={}", receipt.getId());
            throw new ReceiptConflictException(MSG_RECEIPT_NO_TOTAL);
        }
        return total;
    }

    /**
     * Refuses a scanned receipt that looks like one the user has saved already: a transaction of the same direction and
     * amount, dated in the same minute, at the same seller (compared once normalized; when either side has no seller,
     * only the other three count). Two different clientIds are two scans, so this catches what the idempotency key
     * cannot. The oldest match is the one named in the 409.
     */
    private void refuseDuplicateReceipt(Transaction transaction, Long userId) {
        if (transaction.getTransactionDate() == null || transaction.getAmount() == null) {
            return;
        }
        LocalDateTime minuteStart = transaction.getTransactionDate().truncatedTo(ChronoUnit.MINUTES);
        String seller = normalizedSeller(transaction.getReceipt());
        transactionRepo.findPossibleReceiptDuplicates(userId, transaction.isExpense(), transaction.getAmount(),
                        minuteStart, minuteStart.plusMinutes(1)).stream()
                .filter(candidate -> sameSellerOrUnknown(seller, normalizedSeller(candidate.getReceipt())))
                .findFirst()
                .ifPresent(existing -> {
                    log.warn("Scanned receipt refused as a likely duplicate, userId={}, existingTransactionId={}",
                            userId, existing.getId());
                    throw new DuplicateReceiptException(MSG_DUPLICATE_RECEIPT, existing.getId(),
                            existing.getTransactionDate());
                });
    }

    private static boolean sameSellerOrUnknown(String seller, String otherSeller) {
        return seller == null || otherSeller == null || seller.equals(otherSeller);
    }

    /**
     * The seller of a receipt as it is compared: lower case, without accents (đ becomes d), punctuation and runs of
     * spaces collapsed to one space. Null when there is no receipt or no seller worth comparing.
     */
    static String normalizedSeller(Receipt receipt) {
        if (receipt == null || receipt.getVendorName() == null) {
            return null;
        }
        String decomposed = Normalizer.normalize(receipt.getVendorName().toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
        String plain = COMBINING_MARKS.matcher(decomposed).replaceAll("").replace(VIETNAMESE_D, LATIN_D);
        String normalized = NOT_LETTER_OR_DIGIT.matcher(plain).replaceAll(" ").trim();
        return normalized.isEmpty() ? null : normalized;
    }

    /** What a checkout answers: the transaction, and the wallet as it is now. A repeated checkout gets the same shape. */
    private static Map<String, Object> checkoutResponse(Transaction transaction, User owner) {
        boolean lowBalance = owner.getWalletBalance().compareTo(LOW_BALANCE_THRESHOLD) < 0;

        Map<String, Object> responseData = new HashMap<>();
        responseData.put(KEY_TRANSACTION_ID, transaction.getId());
        responseData.put(KEY_FINAL_AMOUNT, transaction.getAmount());
        responseData.put(KEY_REMAINING_BALANCE, owner.getWalletBalance());
        responseData.put(KEY_WARNING, lowBalance ? MSG_LOW_BALANCE : "");
        return responseData;
    }

    /**
     * An idempotency key as it is stored and looked up: trimmed, and null when the request sent none or only blanks.
     * Shared with ReceiptProcessingService, whose retry takes the same kind of key.
     */
    static String normalizeClientId(String clientId) {
        if (clientId == null || clientId.isBlank()) {
            return null;
        }
        return clientId.trim();
    }

    private static String normalizeOptionalText(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        return text.trim();
    }

    private static boolean hasCategory(TransactionUpdateRequestDto request) {
        return request.getCategoryId() != null
                || (request.getCategoryName() != null && !request.getCategoryName().isBlank());
    }

    /**
     * By id or by name (see {@link CategoryService#resolveOrCreate}), among the default categories and those of [owner],
     * the user the transaction belongs to; a new one is typed after the transaction.
     */
    private Category resolveCategory(Long categoryId, String categoryName, boolean isExpense, User owner, AuditActor actor) {
        return categoryService.resolveOrCreate(categoryId, categoryName, CategoryService.typeOf(isExpense), owner, actor);
    }

    /** What an edit changes, field by field: the amount, the direction and the category with their values, the rest by name. */
    private static String describeChanges(Transaction transaction, TransactionUpdateRequestDto request, BigDecimal newAmount,
                                          boolean newExpense, Category newCategory, boolean dateChanges) {
        List<String> changes = new ArrayList<>();
        if (newAmount.compareTo(transaction.getAmount()) != 0) {
            changes.add(String.format(AUDIT_CHANGE_AMOUNT, transaction.getAmount().toPlainString(), newAmount.toPlainString()));
        }
        if (newExpense != transaction.isExpense()) {
            changes.add(String.format(AUDIT_CHANGE_DIRECTION, direction(transaction.isExpense()), direction(newExpense)));
        }
        Long categoryBefore = categoryIdOf(transaction);
        if (newCategory != null && !Objects.equals(newCategory.getId(), categoryBefore)) {
            changes.add(String.format(AUDIT_CHANGE_CATEGORY, categoryBefore, newCategory.getId()));
        }
        if (request.getNote() != null) {
            String noteAfter = request.getNote().isBlank() ? null : request.getNote().trim();
            if (!Objects.equals(noteAfter, transaction.getNote())) {
                changes.add(AUDIT_CHANGE_NOTE);
            }
        }
        if (Boolean.TRUE.equals(request.getClearRating())) {
            if (transaction.getRating() != null) {
                changes.add(AUDIT_CHANGE_RATING);
            }
        } else if (request.getRating() != null) {
            if (transaction.getRating() == null || request.getRating().compareTo(transaction.getRating()) != 0) {
                changes.add(AUDIT_CHANGE_RATING);
            }
        }
        if (request.getReviewNote() != null) {
            String reviewNoteAfter = request.getReviewNote().isBlank() ? null : request.getReviewNote().trim();
            if (!Objects.equals(reviewNoteAfter, transaction.getReviewNote())) {
                changes.add(AUDIT_CHANGE_REVIEW_NOTE);
            }
        }
        if (dateChanges) {
            changes.add(AUDIT_CHANGE_DATE);
        }
        if (request.getPaymentMethod() != null && !request.getPaymentMethod().trim().equals(transaction.getPaymentMethod())) {
            changes.add(AUDIT_CHANGE_PAYMENT_METHOD);
        }
        return changes.isEmpty() ? AUDIT_NO_CHANGE : String.join(", ", changes);
    }

    private static Long categoryIdOf(Transaction transaction) {
        return transaction.getCategory() != null ? transaction.getCategory().getId() : null;
    }

    private static String direction(boolean isExpense) {
        return isExpense ? AUDIT_EXPENSE : AUDIT_INCOME;
    }

    /** "+" before a positive amount; a negative one carries its own sign. */
    private static String sign(BigDecimal amount) {
        return amount.signum() > 0 ? PLUS : "";
    }

    /** "; ví +20000 VNĐ" for an edit that moved the wallet, nothing for one that did not. */
    private static String walletChangeText(BigDecimal walletChange) {
        return walletChange.signum() == 0 ? "" : String.format(AUDIT_WALLET_CHANGE, sign(walletChange), walletChange.toPlainString());
    }

    /**
     * Refuses (400) a transaction date before {@link DateBounds#EARLIEST_DATE} or more than {@link #FUTURE_DATE_TOLERANCE}
     * past now; null means "not sent".
     */
    private void refuseOutOfRangeDate(LocalDateTime transactionDate, Long userId) {
        if (transactionDate == null) {
            return;
        }
        if (DateBounds.isBeforeEarliest(transactionDate.toLocalDate())) {
            log.warn("Transaction date before the earliest allowed refused, userId={}, transactionDate={}", userId, transactionDate);
            throw new InvalidRequestException(MSG_DATE_TOO_EARLY);
        }
        if (transactionDate.isAfter(LocalDateTime.now(clock).plus(FUTURE_DATE_TOLERANCE))) {
            log.warn("Transaction date in the future refused, userId={}, transactionDate={}", userId, transactionDate);
            throw new InvalidRequestException(MSG_FUTURE_DATE);
        }
    }

    /**
     * Locks the wallet row until the end of the caller's transaction and tells whether its balance covers [amount].
     * Never throws for a shortfall: a caller that must still commit (a payment webhook closing its order as FAILED)
     * decides from the answer, before any write, instead of catching an exception that would mark its transaction
     * rollback-only.
     */
    @Transactional
    public boolean lockWalletAndCheckCovers(Long userId, BigDecimal amount) {
        User locked = entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
        if (locked == null) {
            throw new UserNotFoundException(MSG_USER_NOT_FOUND);
        }
        return locked.getWalletBalance().compareTo(amount) >= 0;
    }

    /** The month of an expense, for the monthly leaderboard; an income (or an undated row) counts for no month. */
    private static Set<YearMonth> expenseMonthOf(boolean isExpense, LocalDateTime date) {
        return isExpense && date != null ? Set.of(YearMonth.from(date)) : Set.of();
    }

    /** What a transaction does to the wallet: an income adds its amount, an expense takes it away. */
    private static BigDecimal signedAmount(BigDecimal amount, boolean isExpense) {
        return isExpense ? amount.negate() : amount;
    }

    /**
     * Locks the wallet row until the end of the transaction and returns it as it is in the database right now. The copy
     * read earlier in the request is forgotten first, because a plain lock would leave it in the persistence context
     * with the balance it had when it was read, and whatever another request committed in between would be lost.
     * (A refresh is not an option: User.transactions cascades ALL, so it would load every transaction of the user.)
     */
    private User lockWallet(User user) {
        entityManager.detach(user);
        User locked = entityManager.find(User.class, user.getId(), LockModeType.PESSIMISTIC_WRITE);
        if (locked == null) {
            throw new UserNotFoundException(MSG_USER_NOT_FOUND);
        }
        return locked;
    }

    /** Adds [change] to the wallet and writes it now. A change that lowers the balance may not take it below zero. */
    private void moveWallet(User owner, BigDecimal change) {
        moveWallet(owner, change, MSG_INSUFFICIENT_BALANCE);
    }

    /** Như {@link #moveWallet(User, BigDecimal)}, với thông báo lỗi riêng của thao tác gọi nó. */
    private void moveWallet(User owner, BigDecimal change, String insufficientBalanceMessage) {
        BigDecimal newBalance = owner.getWalletBalance().add(change);
        if (change.signum() < 0 && newBalance.signum() < 0) {
            log.warn("Wallet change rejected: insufficient balance, userId={}, balance={}, change={}",
                    owner.getId(), owner.getWalletBalance(), change);
            throw new InsufficientBalanceException(insufficientBalanceMessage);
        }
        writeWallet(owner, newBalance);
    }

    private void writeWallet(User owner, BigDecimal newBalance) {
        owner.setWalletBalance(newBalance);
        userRepo.saveAndFlush(owner);
    }
}
