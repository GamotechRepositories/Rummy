package com.rummy.gameservice.wallet;

import com.mongodb.MongoException;
import com.rummy.gameservice.operator.OperationsWalletClient;
import com.rummy.gameservice.operator.OperatorRegistry;
import com.rummy.gameservice.operator.OperatorWalletClient;
import com.rummy.gameservice.operator.OperatorWalletException;
import com.rummy.gameservice.operator.OperatorWalletOutbox;
import com.rummy.gameservice.operator.ProviderSessionDocument;
import com.rummy.gameservice.persistence.document.WalletAccountDocument;
import com.rummy.gameservice.persistence.document.WalletTransactionDocument;
import com.rummy.gameservice.persistence.repository.WalletAccountRepository;
import com.rummy.gameservice.persistence.repository.WalletTransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.UncategorizedMongoDbException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * MongoDB Wallet & Double-Entry Financial Ledger Service.
 *
 * <p>Concurrency: every balance change is a read-modify-write guarded by the account's
 * {@code @Version} field and retried on conflict, so concurrent updates from any number of
 * nodes cannot lose money. When a {@link MongoTransactionManager} is configured the balance
 * update and the ledger insert commit atomically.</p>
 *
 * <p>Idempotency: the unique index on {@code idempotencyKey} is the source of truth.</p>
 *
 * <p>The in-memory store exists only for unit tests (no repositories). With MongoDB
 * configured, a database failure surfaces as an exception — money is never kept in memory.</p>
 */
@Service
public class WalletService {

    private static final Logger log = LoggerFactory.getLogger(WalletService.class);

    private static final int MAX_WRITE_ATTEMPTS = 8;
    private static final int TRANSACTION_HISTORY_LIMIT = 100;
    private static final int SETTLEMENT_CACHE_SIZE = 10_000;
    private static final int BALANCE_CACHE_MAX_SIZE = 10_000;
    private static final long DEFAULT_BALANCE_CACHE_TTL_MS = 4_000L;

    public static final String PLATFORM_TREASURY = "PLATFORM_TREASURY";
    public static final BigDecimal DEFAULT_RAKE_RATE = new BigDecimal("0.15"); // 15% Platform Commission

    private final WalletAccountRepository accountRepository;
    private final WalletTransactionRepository transactionRepository;
    private final TransactionTemplate transactionTemplate;

    private OperatorRegistry operators;
    private OperatorWalletClient operatorWallet;
    private OperatorWalletOutbox outbox;
    private com.rummy.gameservice.matchmaking.BotBudgetService botBudgetService;
    private volatile java.util.function.Function<String, Map<String, String>> escrowIdsLookup;

    @Autowired(required = false)
    private OperationsWalletClient operationsClient;

    @Autowired(required = false)
    private com.rummy.gameservice.operator.OperatorLaunchService operatorLaunches;

    @Autowired(required = false)
    public void setBotBudgetService(com.rummy.gameservice.matchmaking.BotBudgetService botBudgetService) {
        this.botBudgetService = botBudgetService;
    }

    private final Map<String, WalletAccountDocument> memoryAccounts = new ConcurrentHashMap<>();
    private final Map<String, WalletTransactionDocument> memoryTransactions = new ConcurrentHashMap<>();
    private final Object memoryLock = new Object();

    private final Map<String, GameSettlementResult> settlementCache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, GameSettlementResult> eldest) {
                    return size() > SETTLEMENT_CACHE_SIZE;
                }
            });

    private record CachedBalanceSnapshot(BalanceSnapshot snapshot, long expiresAtMs) {}
    private final Map<String, CachedBalanceSnapshot> balanceSnapshotCache = new ConcurrentHashMap<>();
    private volatile long balanceCacheTtlMs = DEFAULT_BALANCE_CACHE_TTL_MS;

    @Value("${rummy.wallet.balance-cache-ttl-ms:4000}")
    public void setBalanceCacheTtlMs(long balanceCacheTtlMs) {
        this.balanceCacheTtlMs = Math.max(0L, balanceCacheTtlMs);
    }

    public void invalidateBalanceCache(String playerId) {
        if (playerId != null) {
            balanceSnapshotCache.remove(playerId);
        }
    }

    @Autowired
    public WalletService(@Autowired(required = false) WalletAccountRepository accountRepository,
                         @Autowired(required = false) WalletTransactionRepository transactionRepository,
                         ObjectProvider<MongoTransactionManager> transactionManager) {
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        MongoTransactionManager txManager = transactionManager != null ? transactionManager.getIfAvailable() : null;
        this.transactionTemplate = txManager != null ? new TransactionTemplate(txManager) : null;
        if (isPersistent() && transactionTemplate == null) {
            log.warn("[Wallet] MongoDB transactions are disabled. Balance and ledger writes are not atomic; "
                    + "set rummy.mongo.transactions.enabled=true on a replica set (Atlas) for production.");
        }
    }

    public WalletService(WalletAccountRepository accountRepository, WalletTransactionRepository transactionRepository) {
        this(accountRepository, transactionRepository, null);
    }

    public WalletService() {
        this(null, null, null);
    }

    @Autowired(required = false)
    public void setOperationsClient(OperationsWalletClient operationsClient) {
        this.operationsClient = operationsClient;
    }

    @Autowired(required = false)
    public void setOperatorLaunches(com.rummy.gameservice.operator.OperatorLaunchService operatorLaunches) {
        this.operatorLaunches = operatorLaunches;
    }

    public void setEscrowIdsLookup(java.util.function.Function<String, Map<String, String>> escrowIdsLookup) {
        this.escrowIdsLookup = escrowIdsLookup;
    }

    /** Players launched by an operator are paid through the operator's wallet API. */
    @Autowired(required = false)
    public void setOperatorWallet(OperatorRegistry operators, OperatorWalletClient operatorWallet, OperatorWalletOutbox outbox) {
        this.operators = operators;
        this.operatorWallet = operatorWallet;
        this.outbox = outbox;
        if (outbox != null) {
            outbox.setBalanceListener(this::recordOperatorBalance);
        }
    }

    private boolean isPersistent() {
        return accountRepository != null && transactionRepository != null;
    }

    private Optional<OperatorRegistry.PlayerRef> operatorPlayer(String playerId) {
        boolean hasWalletGateway = operatorWallet != null
                || (operationsClient != null && operationsClient.isConfigured());
        return operators != null && hasWalletGateway ? operators.player(playerId) : Optional.empty();
    }

    public record BalanceSnapshot(
            BigDecimal balance,
            String currency,
            String lang,
            String closeUrl,
            boolean sessionInvalid,
            String sessionErrorCode
    ) {}

    /**
     * Fetches the player's spendable balance together with Operations session state (invalid token / close_url).
     * Uses a short bounded TTL cache (invalidated immediately on every wallet mutation) so rapid UI polls
     * do not flood the external Operations HTTP API or MongoDB.
     */
    public BalanceSnapshot fetchBalanceSnapshot(String playerId) {
        long ttl = balanceCacheTtlMs;
        if (ttl > 0 && playerId != null) {
            CachedBalanceSnapshot cached = balanceSnapshotCache.get(playerId);
            if (cached != null) {
                if (System.currentTimeMillis() < cached.expiresAtMs()) {
                    return cached.snapshot();
                }
                balanceSnapshotCache.remove(playerId, cached);
            }
        }

        String currency = WalletAccountDocument.CURRENCY;
        String lang = "en";
        String closeUrl = null;
        boolean cacheable = true;
        if (operatorLaunches != null) {
            Optional<ProviderSessionDocument> sessionOpt = operatorLaunches.getProviderSession(playerId);
            if (sessionOpt.isPresent()) {
                ProviderSessionDocument s = sessionOpt.get();
                if (s.getCurrency() != null && !s.getCurrency().isBlank()) {
                    currency = s.getCurrency();
                }
                if (s.getLang() != null && !s.getLang().isBlank()) {
                    lang = s.getLang();
                }
                closeUrl = s.getCloseUrl();
                if (operationsClient != null && operationsClient.isConfigured()) {
                    try {
                        OperationsWalletClient.Reply reply = operationsClient.getBalance(s.getSessionToken(), s.getPartnerCode());
                        if (reply.ok() && reply.balance() != null) {
                            recordOperatorBalance(playerId, reply.balance());
                            BalanceSnapshot okSnap = new BalanceSnapshot(reply.balance(), currency, lang, closeUrl, false, null);
                            cacheBalanceSnapshot(playerId, okSnap, ttl);
                            return okSnap;
                        }
                        if (reply.sessionInvalid()) {
                            log.warn("[Wallet] Operations session invalid for {}: {} ({})",
                                    playerId, reply.errorCode(), reply.rawMessage());
                            BigDecimal fallback = getOrCreateWallet(playerId).getBalance();
                            return new BalanceSnapshot(fallback, currency, lang, closeUrl, true, reply.errorCode());
                        }
                        cacheable = false;
                        log.warn("[Wallet] Operations balance returned status=false for {}: {}",
                                playerId, reply.rawMessage());
                    } catch (OperatorWalletException e) {
                        log.warn("[Wallet] Balance from Operations unavailable for {}: {}", playerId, e.getMessage());
                        if (e.isSessionInvalid()) {
                            BigDecimal fallback = getOrCreateWallet(playerId).getBalance();
                            return new BalanceSnapshot(fallback, currency, lang, closeUrl, true, e.getErrorCode());
                        }
                        cacheable = false;
                    }
                }
            }
        }
        BalanceSnapshot snapshot = new BalanceSnapshot(balanceOfDirectOrLedger(playerId), currency, lang, closeUrl, false, null);
        if (cacheable) {
            cacheBalanceSnapshot(playerId, snapshot, ttl);
        }
        return snapshot;
    }

    private void cacheBalanceSnapshot(String playerId, BalanceSnapshot snapshot, long ttl) {
        if (ttl <= 0 || playerId == null || snapshot == null || snapshot.sessionInvalid()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (balanceSnapshotCache.size() >= BALANCE_CACHE_MAX_SIZE) {
            balanceSnapshotCache.entrySet().removeIf(e -> now >= e.getValue().expiresAtMs());
            if (balanceSnapshotCache.size() >= BALANCE_CACHE_MAX_SIZE) {
                balanceSnapshotCache.clear();
            }
        }
        balanceSnapshotCache.put(playerId, new CachedBalanceSnapshot(snapshot, now + ttl));
    }

    /**
     * The player's spendable balance: authoritative from Operations (2051) or the direct operator,
     * falling back to the last known balance if unavailable, else this platform's ledger balance.
     */
    public BigDecimal balanceOf(String playerId) {
        if (operationsClient != null && operationsClient.isConfigured() && operatorLaunches != null) {
            Optional<ProviderSessionDocument> sessionOpt = operatorLaunches.getProviderSession(playerId);
            if (sessionOpt.isPresent()) {
                ProviderSessionDocument s = sessionOpt.get();
                try {
                    OperationsWalletClient.Reply reply = operationsClient.getBalance(s.getSessionToken(), s.getPartnerCode());
                    if (reply.ok() && reply.balance() != null) {
                        recordOperatorBalance(playerId, reply.balance());
                        return reply.balance();
                    }
                } catch (OperatorWalletException e) {
                    log.warn("[Wallet] Operations balance unavailable for {}: {}", playerId, e.getMessage());
                }
            }
        }
        return balanceOfDirectOrLedger(playerId);
    }

    private BigDecimal balanceOfDirectOrLedger(String playerId) {
        Optional<OperatorRegistry.PlayerRef> player = operatorPlayer(playerId);
        if (player.isPresent() && operatorWallet != null) {
            try {
                OperatorWalletClient.Reply reply = operatorWallet.balance(player.get());
                if (reply.ok() && reply.balance() != null) {
                    recordOperatorBalance(playerId, reply.balance());
                    return reply.balance();
                }
                log.warn("[Wallet] Operator {} answered {} to a balance request", player.get().operatorId(), reply.status());
            } catch (OperatorWalletException e) {
                log.warn("[Wallet] Balance from operator {} unavailable: {}", player.get().operatorId(), e.getMessage());
            }
        }
        return getOrCreateWallet(playerId).getBalance();
    }

    /**
     * Retrieves or lazily provisions a player's wallet account (opening balance zero).
     */
    public WalletAccountDocument getOrCreateWallet(String playerId) {
        Objects.requireNonNull(playerId, "playerId");
        if (!isPersistent()) {
            return memoryAccounts.computeIfAbsent(playerId, WalletAccountDocument::new);
        }
        Optional<WalletAccountDocument> existing = accountRepository.findByPlayerId(playerId);
        if (existing.isPresent()) {
            return existing.get();
        }
        try {
            return accountRepository.insert(new WalletAccountDocument(playerId));
        } catch (DuplicateKeyException raced) {
            return accountRepository.findByPlayerId(playerId)
                    .orElseThrow(() -> new IllegalStateException("Wallet for " + playerId + " vanished after duplicate insert"));
        }
    }

    /**
     * Atomically credits a player's wallet with idempotency guarantee.
     */
    public WalletTransactionDocument credit(String playerId, BigDecimal amount, String type,
                                            String idempotencyKey, String gameId,
                                            String description, Map<String, Object> meta) {
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Credit amount must be strictly positive");
        }
        return applyChange(playerId, amount, type, idempotencyKey, gameId, description, meta);
    }

    /**
     * Atomically debits a player's wallet with balance check and idempotency guarantee.
     */
    public WalletTransactionDocument debit(String playerId, BigDecimal amount, String type,
                                           String idempotencyKey, String gameId,
                                           String description, Map<String, Object> meta) {
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Debit amount must be strictly positive");
        }
        return applyChange(playerId, amount.negate(), type, idempotencyKey, gameId, description, meta);
    }

    private WalletTransactionDocument applyChange(String playerId, BigDecimal delta, String type,
                                                  String idempotencyKey, String gameId,
                                                  String description, Map<String, Object> meta) {
        Objects.requireNonNull(playerId, "playerId");
        invalidateBalanceCache(playerId);
        try {
            String key = idempotencyKey != null ? idempotencyKey : type + "_" + UUID.randomUUID();

            Optional<OperatorRegistry.PlayerRef> operatorPlayer = operatorPlayer(playerId);
            if (operatorPlayer.isPresent()) {
                return applyOperatorChange(operatorPlayer.get(), delta, type, key, gameId, description, meta);
            }

            if (!isPersistent()) {
                return applyChangeInMemory(playerId, delta, type, key, gameId, description, meta);
            }

            Optional<WalletTransactionDocument> existing = transactionRepository.findByIdempotencyKey(key);
            if (existing.isPresent()) {
                log.info("[Wallet] Transaction with idempotencyKey={} already processed, returning existing record", key);
                return existing.get();
            }

            getOrCreateWallet(playerId);

            for (int attempt = 1; attempt <= MAX_WRITE_ATTEMPTS; attempt++) {
                try {
                    WalletTransactionDocument tx = runAtomically(() ->
                            writeChange(playerId, delta, type, key, gameId, description, meta));
                    log.info("[Wallet] {} {} for player={} (balance: {} -> {}) [idempotencyKey={}]",
                            delta.signum() >= 0 ? "Credited" : "Debited", delta.abs(), playerId,
                            tx.getBalanceBefore(), tx.getBalanceAfter(), key);
                    return tx;
                } catch (TransientDataAccessException e) {
                    // Includes OptimisticLockingFailureException (version conflict).
                    backoff(attempt);
                } catch (UncategorizedMongoDbException e) {
                    if (!isTransientTransactionError(e)) {
                        throw e;
                    }
                    backoff(attempt);
                } catch (DuplicateKeyException e) {
                    return transactionRepository.findByIdempotencyKey(key).orElseThrow(() -> e);
                }
            }
            throw new IllegalStateException("Wallet for player " + playerId + " is busy, please retry");
        } finally {
            invalidateBalanceCache(playerId);
        }
    }

    private WalletTransactionDocument writeChange(String playerId, BigDecimal delta, String type, String key,
                                                  String gameId, String description, Map<String, Object> meta) {
        WalletAccountDocument account = accountRepository.findByPlayerId(playerId)
                .orElseThrow(() -> new IllegalStateException("Wallet not found for " + playerId));
        BigDecimal before = account.getBalance();
        BigDecimal after = before.add(delta);
        if (after.signum() < 0 && !PLATFORM_TREASURY.equals(playerId)) {
            throw insufficientBalance(playerId, before, delta.negate());
        }
        applyBalanceAdjustment(account, delta, type, playerId);
        account.setUpdatedAt(Instant.now());
        accountRepository.save(account);

        WalletTransactionDocument tx = new WalletTransactionDocument(
                key, playerId, gameId, type, delta.abs(), before, after, account.getCurrency(), description, meta);
        try {
            return transactionRepository.insert(tx);
        } catch (DuplicateKeyException e) {
            if (transactionTemplate == null) {
                revertBalance(playerId, delta);
            }
            throw e;
        }
    }

    /** Non-transactional fallback: undo a balance change whose ledger insert lost an idempotency race. */
    private void revertBalance(String playerId, BigDecimal delta) {
        for (int attempt = 1; attempt <= MAX_WRITE_ATTEMPTS; attempt++) {
            try {
                WalletAccountDocument account = accountRepository.findByPlayerId(playerId).orElseThrow();
                applyBalanceAdjustment(account, delta.negate(), "REVERT", playerId);
                account.setUpdatedAt(Instant.now());
                accountRepository.save(account);
                return;
            } catch (OptimisticLockingFailureException e) {
                backoff(attempt);
            }
        }
        log.error("[Wallet] RECONCILE REQUIRED: could not revert duplicate change of {} for player {}", delta, playerId);
    }

    private <T> T runAtomically(java.util.function.Supplier<T> work) {
        if (transactionTemplate == null) {
            return work.get();
        }
        return transactionTemplate.execute(status -> work.get());
    }

    private WalletTransactionDocument applyChangeInMemory(String playerId, BigDecimal delta, String type, String key,
                                                          String gameId, String description, Map<String, Object> meta) {
        synchronized (memoryLock) {
            WalletTransactionDocument existing = memoryTransactions.get(key);
            if (existing != null) {
                return existing;
            }
            WalletAccountDocument account = memoryAccounts.computeIfAbsent(playerId, WalletAccountDocument::new);
            BigDecimal before = account.getBalance();
            BigDecimal after = before.add(delta);
            if (after.signum() < 0 && !PLATFORM_TREASURY.equals(playerId)) {
                throw insufficientBalance(playerId, before, delta.negate());
            }
            applyBalanceAdjustment(account, delta, type, playerId);
            account.setUpdatedAt(Instant.now());
            WalletTransactionDocument tx = new WalletTransactionDocument(
                    key, playerId, gameId, type, delta.abs(), before, after, account.getCurrency(), description, meta);
            memoryTransactions.put(key, tx);
            return tx;
        }
    }

    /**
     * Segregates deposits, winnings, and bonuses based on RMG compliance:
     * - "GAME_WIN", "BOT_HOUSE_WIN", & "TOURNAMENT_PRIZE" increase winningsBalance.
     * - "PROMOTIONAL_CREDIT" & "BONUS" increase bonusBalance.
     * - "DEPOSIT", "GAME_REFUND", or general deposit increases depositBalance.
     * - "WITHDRAWAL" can only withdraw from winningsBalance.
     * - Stakes are debited prioritizing Bonus -> Deposit -> Winnings.
     */
    private void applyBalanceAdjustment(WalletAccountDocument account, BigDecimal delta, String type, String playerId) {
        if (PLATFORM_TREASURY.equals(playerId)) {
            account.setBalance(account.getBalance().add(delta));
            return;
        }

        if (delta.signum() >= 0) {
            BigDecimal amount = delta;
            if ("GAME_WIN".equalsIgnoreCase(type)
                    || "BOT_HOUSE_WIN".equalsIgnoreCase(type)
                    || "TOURNAMENT_PRIZE".equalsIgnoreCase(type)) {
                account.setWinningsBalance(account.getWinningsBalance().add(amount));
            } else if ("PROMOTIONAL_CREDIT".equalsIgnoreCase(type) || (type != null && type.toUpperCase().contains("BONUS"))) {
                account.setBonusBalance(account.getBonusBalance().add(amount));
            } else {
                account.setDepositBalance(account.getDepositBalance().add(amount));
            }
        } else {
            BigDecimal amount = delta.abs();
            if ("WITHDRAWAL".equalsIgnoreCase(type)) {
                // In B2B model, operator cashier manages withdrawal permissions.
                // Withdrawal deducts from winnings first, then deposit balance.
                BigDecimal remaining = amount;
                BigDecimal win = account.getWinningsBalance();
                if (win.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal deductWin = win.min(remaining);
                    account.setWinningsBalance(win.subtract(deductWin));
                    remaining = remaining.subtract(deductWin);
                }
                if (remaining.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal dep = account.getDepositBalance();
                    if (dep.compareTo(BigDecimal.ZERO) > 0) {
                        BigDecimal deductDep = dep.min(remaining);
                        account.setDepositBalance(dep.subtract(deductDep));
                        remaining = remaining.subtract(deductDep);
                    }
                }
                if (remaining.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal bonus = account.getBonusBalance();
                    account.setBonusBalance(bonus.subtract(remaining));
                }
            } else {
                BigDecimal remaining = amount;
                BigDecimal bonus = account.getBonusBalance();
                if (bonus.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal deductBonus = bonus.min(remaining);
                    account.setBonusBalance(bonus.subtract(deductBonus));
                    remaining = remaining.subtract(deductBonus);
                }
                if (remaining.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal dep = account.getDepositBalance();
                    if (dep.compareTo(BigDecimal.ZERO) > 0) {
                        BigDecimal deductDep = dep.min(remaining);
                        account.setDepositBalance(dep.subtract(deductDep));
                        remaining = remaining.subtract(deductDep);
                    }
                }
                if (remaining.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal win = account.getWinningsBalance();
                    account.setWinningsBalance(win.subtract(remaining));
                }
            }
        }
        account.syncTotalBalance();
    }

    private static final Set<String> REFUND_TYPES = Set.of(
            "GAME_REFUND",
            "GAME_ABORT_REFUND",
            "GAME_CRASH_REFUND",
            "GAME_ENTRY_REFUND",
            "REJOIN_REFUND",
            "PRIVATE_ROOM_REFUND",
            "TOURNAMENT_REFUND",
            "ROLLBACK"
    );

    private static InsufficientBalanceException insufficientBalance(String playerId, BigDecimal balance, BigDecimal required) {
        return new InsufficientBalanceException("Insufficient balance for player " + playerId
                + ". Balance: ₹" + (balance != null ? balance : "?") + ", Required: ₹" + required);
    }

    /**
     * Debits or credits an operator / Operations player through the configured wallet API, then mirrors it in our ledger.
     * For Operations (2052 {@code /api/v1/wallet/credit-transfer}):
     * <ul>
     *   <li>Stakes/debits send {@code ttype=1, game_type="spin", bet=amount, win=0} with retry on transient ERR-0020/0021.</li>
     *   <li>Wins/tournament prizes send {@code ttype=1, bet=0, win=amount}.</li>
     *   <li>Partial points refunds ({@code GAME_REFUND}) and aborted/crashed/cancelled refunds send
     *       {@code ttype=2, game_type="refund", bet=amount, win=0} with the original debit {@code roundid}.</li>
     *   <li>Failed credits/refunds are queued in {@link OperatorWalletOutbox} with the exact same {@code tranid}.</li>
     * </ul>
     */
    private WalletTransactionDocument applyOperatorChange(OperatorRegistry.PlayerRef player, BigDecimal delta, String type,
                                                          String key, String gameId, String description,
                                                          Map<String, Object> meta) {
        Optional<WalletTransactionDocument> existing = findTransaction(key);
        if (existing.isPresent()) {
            return existing.get();
        }
        BigDecimal amount = delta.abs();

        if (operationsClient != null && operationsClient.isConfigured() && operatorLaunches != null) {
            Optional<ProviderSessionDocument> sessionOpt = operatorLaunches.getProviderSession(player.playerId());
            if (sessionOpt.isPresent()) {
                return applyOperationsChange(player, sessionOpt.get(), delta, amount, type, key, gameId, description, meta);
            }
        }

        if (operatorWallet == null) {
            throw new OperatorWalletException("Operator wallet client unavailable", false);
        }
        OperatorWalletClient.Reply reply;
        if (delta.signum() < 0) {
            try {
                reply = operatorWallet.debit(player, key, amount, gameId, type, description);
            } catch (OperatorWalletException e) {
                if (e.isUncertain()) {
                    outbox.enqueue(OperatorWalletOutbox.Kind.ROLLBACK, player, key, amount, gameId, type, description, e.getMessage());
                }
                throw new OperatorWalletException("Wallet unavailable, please try again: " + e.getMessage(), false);
            }
            if (reply.status() == OperatorWalletClient.Status.INSUFFICIENT_FUNDS) {
                throw insufficientBalance(player.playerId(), reply.balance(), amount);
            }
            if (!reply.ok()) {
                throw new OperatorWalletException("Operator refused the debit: " + reply.status(), false);
            }
        } else {
            try {
                reply = operatorWallet.credit(player, key, amount, gameId, type, description);
            } catch (OperatorWalletException e) {
                outbox.enqueue(OperatorWalletOutbox.Kind.CREDIT, player, key, amount, gameId, type, description, e.getMessage());
                return recordOperatorTransaction(player, delta, type, key, gameId, description, meta, null);
            }
            if (!reply.ok()) {
                outbox.enqueue(OperatorWalletOutbox.Kind.CREDIT, player, key, amount, gameId, type, description,
                        "operator answered " + reply.status());
                return recordOperatorTransaction(player, delta, type, key, gameId, description, meta, null);
            }
        }
        try {
            return recordOperatorTransaction(player, delta, type, key, gameId, description, meta, reply);
        } catch (RuntimeException e) {
            if (delta.signum() < 0) {
                // The player was charged but we cannot record it, so the caller will treat the debit as failed.
                outbox.enqueue(OperatorWalletOutbox.Kind.ROLLBACK, player, key, amount, gameId, type, description,
                        "ledger write failed: " + e.getMessage());
            }
            throw e;
        }
    }

    /**
     * Mirrors an operator wallet movement in our ledger. {@code confirmed} null means the credit is queued:
     * the balance is left as last known and the entry is marked so.
     */
    private WalletTransactionDocument recordOperatorTransaction(OperatorRegistry.PlayerRef player, BigDecimal delta, String type,
                                                                String key, String gameId, String description,
                                                                Map<String, Object> meta, OperatorWalletClient.Reply confirmed) {
        Map<String, Object> fullMeta = new HashMap<>(meta != null ? meta : Map.of());
        fullMeta.put("operatorId", player.operatorId());
        fullMeta.put("operatorStatus", confirmed != null ? "CONFIRMED" : "QUEUED");
        BigDecimal reported = confirmed != null ? confirmed.balance() : null;
        String playerId = player.playerId();
        if (!isPersistent()) {
            synchronized (memoryLock) {
                WalletTransactionDocument existing = memoryTransactions.get(key);
                if (existing != null) {
                    return existing;
                }
                WalletAccountDocument account = memoryAccounts.computeIfAbsent(playerId, WalletAccountDocument::new);
                WalletTransactionDocument tx = mirror(account, playerId, delta, type, key, gameId, description, fullMeta, reported, confirmed != null);
                memoryTransactions.put(key, tx);
                return tx;
            }
        }
        getOrCreateWallet(playerId);
        for (int attempt = 1; attempt <= MAX_WRITE_ATTEMPTS; attempt++) {
            try {
                return runAtomically(() -> {
                    WalletAccountDocument account = accountRepository.findByPlayerId(playerId).orElseThrow();
                    WalletTransactionDocument tx = mirror(account, playerId, delta, type, key, gameId, description, fullMeta, reported, confirmed != null);
                    accountRepository.save(account);
                    return transactionRepository.insert(tx);
                });
            } catch (TransientDataAccessException e) {
                backoff(attempt);
            } catch (UncategorizedMongoDbException e) {
                if (!isTransientTransactionError(e)) {
                    throw e;
                }
                backoff(attempt);
            } catch (DuplicateKeyException e) {
                return transactionRepository.findByIdempotencyKey(key).orElseThrow(() -> e);
            }
        }
        throw new IllegalStateException("Wallet for player " + playerId + " is busy, please retry");
    }

    private static WalletTransactionDocument mirror(WalletAccountDocument account, String playerId, BigDecimal delta, String type,
                                                    String key, String gameId, String description, Map<String, Object> meta,
                                                    BigDecimal reported, boolean confirmed) {
        BigDecimal after = reported != null ? reported : confirmed ? account.getBalance().add(delta) : account.getBalance();
        BigDecimal before = confirmed ? after.subtract(delta) : after;
        account.setBalance(after);
        account.setUpdatedAt(Instant.now());
        return new WalletTransactionDocument(key, playerId, gameId, type, delta.abs(), before, after,
                WalletAccountDocument.CURRENCY, description, meta);
    }

    private WalletTransactionDocument applyOperationsChange(OperatorRegistry.PlayerRef player,
                                                              ProviderSessionDocument session,
                                                              BigDecimal delta,
                                                              BigDecimal amount,
                                                              String type,
                                                              String key,
                                                              String gameId,
                                                              String description,
                                                              Map<String, Object> meta) {
        if (delta.signum() < 0) {
            String roundId = resolveRoundId(gameId, key, meta);
            OperationsWalletClient.Reply reply;
            try {
                reply = operationsClient.creditTransfer(new OperationsWalletClient.TransferRequest(
                        session.getSessionToken(),
                        session.getPartnerCode(),
                        session.getUserId(),
                        session.getGid(),
                        amount,
                        BigDecimal.ZERO,
                        OperationsWalletClient.GAME_TYPE_SPIN,
                        key,
                        OperationsWalletClient.TTYPE_PLAY,
                        roundId
                ));
            } catch (OperatorWalletException e) {
                if (e.isUncertain()) {
                    log.error("[OperationsWallet] RECONCILE: debit tranid={} (roundId={}) remained uncertain after retries: {}",
                            key, roundId, e.getMessage());
                }
                throw e;
            }
            if (!reply.ok()) {
                if (reply.insufficientFunds()) {
                    BigDecimal known = getOrCreateWallet(player.playerId()).getBalance();
                    throw insufficientBalance(player.playerId(), known, amount);
                }
                String msg = reply.rawMessage() != null ? reply.rawMessage() : "Operations refused bet";
                throw new OperatorWalletException(msg, false, reply.sessionInvalid(), reply.errorCode());
            }
            if (reply.balance() != null) {
                recordOperatorBalance(player.playerId(), reply.balance());
            }
            Map<String, Object> debitMeta = new HashMap<>(meta != null ? meta : Map.of());
            debitMeta.put("debitRoundId", roundId);
            return recordOperatorTransaction(player, delta, type, key, gameId, description, debitMeta,
                    new OperatorWalletClient.Reply(OperatorWalletClient.Status.OK, reply.balance()));
        }

        boolean isRefund = type != null && REFUND_TYPES.contains(type.toUpperCase(Locale.ROOT));
        int ttype = isRefund ? OperationsWalletClient.TTYPE_REFUND : OperationsWalletClient.TTYPE_PLAY;
        String gameType = isRefund
                ? OperationsWalletClient.GAME_TYPE_REFUND
                : ("TOURNAMENT_PRIZE".equalsIgnoreCase(type)
                    ? OperationsWalletClient.GAME_TYPE_BONUS
                    : OperationsWalletClient.GAME_TYPE_SPIN);
        BigDecimal bet = isRefund ? amount : BigDecimal.ZERO;
        BigDecimal win = isRefund ? BigDecimal.ZERO : amount;
        String roundId = isRefund
                ? resolveRefundRoundId(player.playerId(), gameId, key, meta)
                : resolveRoundId(gameId, key, meta);

        try {
            OperationsWalletClient.Reply reply = operationsClient.creditTransfer(new OperationsWalletClient.TransferRequest(
                    session.getSessionToken(),
                    session.getPartnerCode(),
                    session.getUserId(),
                    session.getGid(),
                    bet,
                    win,
                    gameType,
                    key,
                    ttype,
                    roundId
            ));
            if (reply.ok()) {
                if (reply.balance() != null) {
                    recordOperatorBalance(player.playerId(), reply.balance());
                }
                return recordOperatorTransaction(player, delta, type, key, gameId, description, meta,
                        new OperatorWalletClient.Reply(OperatorWalletClient.Status.OK, reply.balance()));
            }
            String refuseReason = "Operations returned status=false (" + reply.errorCode() + "): " + reply.rawMessage();
            log.warn("[OperationsWallet] Transfer tranid={} failed — queuing in outbox: {}", key, refuseReason);
            if (outbox != null) {
                outbox.enqueueOperationsTransfer(
                        player, session, key, bet, win, gameType, ttype, roundId, type, description, refuseReason);
            }
            return recordOperatorTransaction(player, delta, type, key, gameId, description, meta, null);
        } catch (Exception e) {
            log.warn("[OperationsWallet] Transfer tranid={} error — queuing in outbox: {}", key, e.getMessage());
            if (outbox != null) {
                outbox.enqueueOperationsTransfer(
                        player, session, key, bet, win, gameType, ttype, roundId, type, description, e.getMessage());
            }
            return recordOperatorTransaction(player, delta, type, key, gameId, description, meta, null);
        }
    }

    private String resolveRoundId(String gameId, String key, Map<String, Object> meta) {
        if (gameId != null && !gameId.isBlank()) {
            return gameId;
        }
        if (meta != null && meta.get("ticketId") != null) {
            String t = String.valueOf(meta.get("ticketId")).trim();
            if (!t.isEmpty()) return t;
        }
        return key;
    }

    private String resolveRefundRoundId(String playerId, String gameId, String key, Map<String, Object> meta) {
        if (meta != null && meta.get("escrowId") != null) {
            Optional<WalletTransactionDocument> orig = findTransaction(String.valueOf(meta.get("escrowId")));
            if (orig.isPresent()) {
                String debitRound = extractDebitRoundId(orig.get());
                if (debitRound != null) {
                    return debitRound;
                }
            }
        }
        if (playerId != null && gameId != null && !gameId.isBlank()) {
            for (WalletTransactionDocument tx : findTransactionsByGameId(gameId)) {
                if (playerId.equals(tx.getPlayerId())) {
                    String debitRound = extractDebitRoundId(tx);
                    if (debitRound != null && tx.getMetadata() != null && tx.getMetadata().containsKey("debitRoundId")) {
                        return debitRound;
                    }
                }
            }
        }
        return resolveRoundId(gameId, key, meta);
    }

    private static String extractDebitRoundId(WalletTransactionDocument orig) {
        if (orig.getMetadata() != null && orig.getMetadata().get("debitRoundId") != null) {
            String r = String.valueOf(orig.getMetadata().get("debitRoundId")).trim();
            if (!r.isEmpty()) return r;
        }
        if (orig.getGameId() != null && !orig.getGameId().isBlank()) {
            return orig.getGameId();
        }
        return null;
    }

    private List<WalletTransactionDocument> findTransactionsByGameId(String gameId) {
        if (!isPersistent()) {
            List<WalletTransactionDocument> matches = new ArrayList<>();
            for (WalletTransactionDocument tx : memoryTransactions.values()) {
                if (gameId.equals(tx.getGameId())) {
                    matches.add(tx);
                }
            }
            return matches;
        }
        return transactionRepository.findByGameId(gameId);
    }

    /** Updates the last known operator balance of a player (best effort). */
    public void recordOperatorBalance(String playerId, BigDecimal balance) {
        invalidateBalanceCache(playerId);
        if (!isPersistent()) {
            memoryAccounts.computeIfAbsent(playerId, WalletAccountDocument::new).setBalance(balance);
            return;
        }
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                WalletAccountDocument account = getOrCreateWallet(playerId);
                if (balance.equals(account.getBalance())) {
                    return;
                }
                account.setBalance(balance);
                account.setUpdatedAt(Instant.now());
                accountRepository.save(account);
                return;
            } catch (OptimisticLockingFailureException e) {
                backoff(attempt);
            } catch (RuntimeException e) {
                log.debug("[Wallet] Could not store operator balance for {}: {}", playerId, e.getMessage());
                return;
            }
        }
    }

    private Optional<WalletTransactionDocument> findTransaction(String key) {
        if (!isPersistent()) {
            return Optional.ofNullable(memoryTransactions.get(key));
        }
        return transactionRepository.findByIdempotencyKey(key);
    }

    private static boolean isTransientTransactionError(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof MongoException me && me.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
                return true;
            }
        }
        return false;
    }

    private static void backoff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(2, 10L * attempt));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while retrying wallet write", ie);
        }
    }

    /**
     * Production-ready P2P Settlement Engine with Variant-aware Rake Calculation (Supreme Court & Legal Skill Gaming compliant):
     * 1. POINTS RUMMY:
     *    - Point value = stakeTier / 80 (cap).
     *    - Each loser loses: min(penaltyPoints * pointValue, stakeTier).
     *    - Any unlost stake (stakeTier - loss) is refunded to the human loser as GAME_REFUND.
     *    - Platform charges 15% Rake on total collected loser losses -> PLATFORM_TREASURY.
     *    - Winner receives: their initial stake back + Net Winner Prize (85% of collected losses).
     * 2. POOL & DEALS RUMMY:
     *    - Fixed entry fee = stakeTier.
     *    - Total Gross Pot = stakeTier * totalPlayers.
     *    - Platform charges 15% Rake on total pot -> PLATFORM_TREASURY.
     *    - Winner receives Net Prize (85% of gross pot) -> GAME_WIN.
     *
     * Every payout uses a deterministic idempotency key derived from gameId, so re-running a
     * settlement (retry, another node) never pays twice.
     */
    public GameSettlementResult settleMatch(String gameId,
                                            String tableId,
                                            String rulesetId,
                                            BigDecimal stakeTier,
                                            String winnerPlayerId,
                                            Map<String, Integer> finalScores,
                                            List<String> allPlayerIds) {
        return settleMatch(gameId, tableId, rulesetId, stakeTier, winnerPlayerId, finalScores, allPlayerIds, Collections.emptyMap());
    }

    public GameSettlementResult settleMatch(String gameId,
                                            String tableId,
                                            String rulesetId,
                                            BigDecimal stakeTier,
                                            String winnerPlayerId,
                                            Map<String, Integer> finalScores,
                                            List<String> allPlayerIds,
                                            Map<String, Integer> rejoinCounts) {
        return settleMatch(gameId, tableId, rulesetId, stakeTier, winnerPlayerId, finalScores, allPlayerIds, rejoinCounts, null);
    }

    /**
     * @param splitDrops pool prize split agreed by the remaining players: drops left per sharing player
     *                   (see {@link PoolSplit}); null or empty for a single winner
     */
    public GameSettlementResult settleMatch(String gameId,
                                            String tableId,
                                            String rulesetId,
                                            BigDecimal stakeTier,
                                            String winnerPlayerId,
                                            Map<String, Integer> finalScores,
                                            List<String> allPlayerIds,
                                            Map<String, Integer> rejoinCounts,
                                            Map<String, Integer> splitDrops) {
        if (stakeTier == null || stakeTier.compareTo(BigDecimal.ZERO) <= 0 || winnerPlayerId == null) {
            log.warn("[Wallet] Skipping settlement: invalid stakeTier ({}) or null winner", stakeTier);
            return null;
        }

        GameSettlementResult cached = settlementCache.get(gameId);
        if (cached != null) {
            log.info("[Wallet] Match gameId={} already settled, returning cached result", gameId);
            return cached;
        }

        List<String> players = (allPlayerIds != null && !allPlayerIds.isEmpty())
                ? new ArrayList<>(allPlayerIds)
                : (finalScores != null ? new ArrayList<>(finalScores.keySet()) : new ArrayList<>(List.of(winnerPlayerId)));

        if (!players.contains(winnerPlayerId)) {
            players.add(winnerPlayerId);
        }

        Map<String, Integer> scores = finalScores != null ? finalScores : Map.of();
        String rId = (rulesetId != null) ? rulesetId.toUpperCase() : "POINTS_13";
        boolean isRummy21 = rId.contains("21") || rId.equals("RUMMY_21");
        boolean isPoints13 = rId.contains("POINT") || rId.equals("POINTS_13");
        boolean isPointsBased = isPoints13 || isRummy21;

        // 21-Card Indian Rummy cap is 120 penalty points (30 first drop, 60 middle drop); 13-Card is 80 penalty points
        int maxPenaltyCap = isRummy21 ? 120 : 80;

        Map<String, String> escrowIdsByPlayer = escrowIdsLookup != null ? escrowIdsLookup.apply(gameId) : Map.of();
        Map<String, GameSettlementResult.PlayerSettlementDetail> details = new LinkedHashMap<>();
        List<String> failedPayouts = new ArrayList<>();
        BigDecimal totalGrossPot = BigDecimal.ZERO;
        BigDecimal humanLoserLosses = BigDecimal.ZERO;
        BigDecimal botLoserLosses = BigDecimal.ZERO;

        if (isPointsBased) {
            // Points Rummy (80 cap for 13 cards, 120 cap for 21 cards). Point value = stakeTier / maxPenaltyCap.
            BigDecimal pointValue = stakeTier.divide(BigDecimal.valueOf(maxPenaltyCap), 4, java.math.RoundingMode.HALF_UP);

            for (String pId : players) {
                if (pId.equals(winnerPlayerId)) {
                    continue;
                }
                int penalty = scores.getOrDefault(pId, maxPenaltyCap);
                penalty = Math.min(maxPenaltyCap, Math.max(0, penalty));

                BigDecimal loss = pointValue.multiply(BigDecimal.valueOf(penalty)).setScale(2, java.math.RoundingMode.HALF_UP);
                loss = loss.min(stakeTier);
                BigDecimal refund = stakeTier.subtract(loss).setScale(2, java.math.RoundingMode.HALF_UP);
                totalGrossPot = totalGrossPot.add(loss);

                if (pId.startsWith("BOT_")) {
                    botLoserLosses = botLoserLosses.add(loss);
                } else {
                    humanLoserLosses = humanLoserLosses.add(loss);
                    if (refund.compareTo(BigDecimal.ZERO) > 0) {
                        // If human player dropped early, refund their unlost stake
                        String refundKey = "REFUND_" + gameId + "_" + pId;
                        Map<String, Object> refundMeta = new HashMap<>();
                        refundMeta.put("gameId", gameId);
                        refundMeta.put("penalty", penalty);
                        refundMeta.put("refund", refund);
                        refundMeta.put("variant", rId);
                        String escrowId = escrowIdsByPlayer != null ? escrowIdsByPlayer.get(pId) : null;
                        if (escrowId != null && !escrowId.isBlank()) {
                            refundMeta.put("escrowId", escrowId);
                        }
                        try {
                            credit(pId, refund, "GAME_REFUND", refundKey, gameId,
                                    "Unlost stake refund (" + penalty + " pts) for " + gameId + " (" + rId + ")",
                                    refundMeta);
                        } catch (Exception e) {
                            log.error("[Wallet] Failed to credit refund {} to {} for gameId={}: {}",
                                    refund, pId, gameId, e.getMessage());
                            failedPayouts.add(refundKey);
                        }
                    }
                }

                details.put(pId, new GameSettlementResult.PlayerSettlementDetail(
                        pId, false, penalty, stakeTier, loss, refund, BigDecimal.ZERO, loss.negate()
                ));
            }
        } else {
            // Pool Rummy (POOL_101, POOL_201) / Deals Rummy (DEALS_RUMMY): Fixed entry fee tournament
            // All participating players contribute their entry fee + rejoin fees to the total gross prize pot
            for (String pId : players) {
                int rejoins = (rejoinCounts != null) ? rejoinCounts.getOrDefault(pId, 0) : 0;
                BigDecimal playerContribution = stakeTier.multiply(BigDecimal.valueOf(1 + rejoins));
                totalGrossPot = totalGrossPot.add(playerContribution);

                if (!pId.equals(winnerPlayerId) && (splitDrops == null || !splitDrops.containsKey(pId))) {
                    if (pId.startsWith("BOT_")) {
                        botLoserLosses = botLoserLosses.add(playerContribution);
                    } else {
                        humanLoserLosses = humanLoserLosses.add(playerContribution);
                    }
                }

                if (pId.equals(winnerPlayerId) || (splitDrops != null && splitDrops.containsKey(pId))) {
                    continue;
                }
                int penalty = scores.getOrDefault(pId, 80);

                details.put(pId, new GameSettlementResult.PlayerSettlementDetail(
                        pId, false, penalty, stakeTier, playerContribution, BigDecimal.ZERO, BigDecimal.ZERO, playerContribution.negate()
                ));
            }
        }

        // Platform Rake (15%) for Game display and prize calculation
        BigDecimal platformRake = totalGrossPot.multiply(DEFAULT_RAKE_RATE).setScale(2, java.math.RoundingMode.HALF_UP);
        BigDecimal netWinnerPrize = totalGrossPot.subtract(platformRake).setScale(2, java.math.RoundingMode.HALF_UP);

        boolean isBotWinner = winnerPlayerId.startsWith("BOT_");
        boolean hasBotLosers = botLoserLosses.compareTo(BigDecimal.ZERO) > 0;

        // REAL RAKE & BOT LOSS SETTLEMENT:
        // Rule: Only real human funds generate real rake!
        // When bots lose against humans, NO phantom rake is credited to Treasury.
        BigDecimal realTreasuryRake = BigDecimal.ZERO;
        if (!hasBotLosers) {
            // Pure P2P match between humans: 100% of rake is real revenue
            realTreasuryRake = platformRake;
        } else if (isBotWinner) {
            // Bot won against humans: Rake is genuine from human losses
            realTreasuryRake = platformRake;
        } else {
            // Human won and bot lost:
            // Rake is NOT credited to Treasury (avoids phantom profit).
            // Any rake taken from human losers beyond winner prize is real, otherwise zero:
            if (humanLoserLosses.compareTo(netWinnerPrize) > 0) {
                realTreasuryRake = humanLoserLosses.subtract(netWinnerPrize).min(platformRake);
            } else {
                realTreasuryRake = BigDecimal.ZERO;
            }
        }

        // Debit Bot House Loss from Treasury only for the actual net shortfall funded by the house
        if (hasBotLosers && !isBotWinner) {
            BigDecimal netHouseLoss;
            if (humanLoserLosses.compareTo(BigDecimal.ZERO) == 0) {
                // 1v1 match: Human vs Bot! Human won, Bot lost!
                netHouseLoss = isPointsBased ? netWinnerPrize : netWinnerPrize.subtract(stakeTier);
            } else {
                // Multiplayer: House covers whatever human losers didn't cover
                netHouseLoss = netWinnerPrize.subtract(humanLoserLosses).max(BigDecimal.ZERO);
            }

            if (netHouseLoss.compareTo(BigDecimal.ZERO) > 0) {
                String botLossKey = "BOT_LOSS_" + gameId;
                try {
                    debit(PLATFORM_TREASURY, netHouseLoss, "BOT_HOUSE_LOSS", botLossKey, gameId,
                            "House Bot net loss for " + gameId + " (" + rId + ")",
                            Map.of("gameId", gameId, "netHouseLoss", netHouseLoss, "variant", rId));
                    if (botBudgetService != null) {
                        botBudgetService.recordBotLoss(netHouseLoss);
                    }
                } catch (Exception e) {
                    log.error("[Wallet] Failed to debit net house bot loss {} in gameId={}: {}",
                            netHouseLoss, gameId, e.getMessage());
                    failedPayouts.add(botLossKey);
                }
            }
        }

        // Record Platform Treasury Rake (only when positive and real)
        if (realTreasuryRake.compareTo(BigDecimal.ZERO) > 0) {
            String rakeKey = "RAKE_" + gameId;
            try {
                credit(PLATFORM_TREASURY, realTreasuryRake, "PLATFORM_RAKE", rakeKey, gameId,
                        "Platform commission rake (15%) for " + gameId + " (" + rId + ")",
                        Map.of("gameId", gameId, "tableId", tableId != null ? tableId : "", "grossPot", totalGrossPot, "rake", realTreasuryRake, "variant", rId));
            } catch (Exception e) {
                log.error("[Wallet] Failed to credit platform rake for gameId={}: {}", gameId, e.getMessage());
                failedPayouts.add(rakeKey);
            }
        }

        Map<String, BigDecimal> splitPayouts = null;
        if (!isPointsBased && splitDrops != null && !splitDrops.isEmpty()) {
            splitPayouts = PoolSplit.payouts(new LinkedHashMap<>(splitDrops), stakeTier, netWinnerPrize).orElse(null);
            if (splitPayouts == null) {
                log.error("[Wallet] Agreed split of {} cannot be paid from prize {}; paying {} the whole prize",
                        gameId, netWinnerPrize, winnerPlayerId);
                for (String pId : splitDrops.keySet()) {
                    if (!pId.equals(winnerPlayerId)) {
                        int rejoins = (rejoinCounts != null) ? rejoinCounts.getOrDefault(pId, 0) : 0;
                        BigDecimal paid = stakeTier.multiply(BigDecimal.valueOf(1 + rejoins));
                        details.put(pId, new GameSettlementResult.PlayerSettlementDetail(
                                pId, false, scores.getOrDefault(pId, 0), stakeTier, paid, BigDecimal.ZERO, BigDecimal.ZERO, paid.negate()));
                    }
                }
            }
        }

        if (splitPayouts != null) {
            for (Map.Entry<String, BigDecimal> share : splitPayouts.entrySet()) {
                String pId = share.getKey();
                int rejoins = (rejoinCounts != null) ? rejoinCounts.getOrDefault(pId, 0) : 0;
                BigDecimal paid = stakeTier.multiply(BigDecimal.valueOf(1 + rejoins));
                String account = pId.startsWith("BOT_") ? PLATFORM_TREASURY : pId;
                String key = (pId.startsWith("BOT_") ? "BOT_WIN_" : "WIN_") + gameId + "_" + pId;
                try {
                    credit(account, share.getValue(), pId.startsWith("BOT_") ? "BOT_HOUSE_WIN" : "GAME_WIN", key, gameId,
                            "Prize split payout for " + gameId + " (" + rulesetId + ")",
                            Map.of("gameId", gameId, "grossPot", totalGrossPot, "rake", platformRake, "netPrize", netWinnerPrize,
                                    "split", true, "dropsLeft", splitDrops.getOrDefault(pId, 0)));
                } catch (Exception e) {
                    log.error("[Wallet] Failed to credit split share {} to {} for gameId={}: {}", share.getValue(), pId, gameId, e.getMessage());
                    failedPayouts.add(key);
                }
                details.put(pId, new GameSettlementResult.PlayerSettlementDetail(
                        pId, true, scores.getOrDefault(pId, 0), stakeTier, BigDecimal.ZERO, BigDecimal.ZERO,
                        share.getValue(), share.getValue().subtract(paid)));
            }
            if (!failedPayouts.isEmpty()) {
                throw new IllegalStateException("Settlement of " + gameId + " incomplete, retrying: " + failedPayouts);
            }
            GameSettlementResult result = new GameSettlementResult(
                    gameId, tableId, rulesetId, winnerPlayerId, stakeTier, totalGrossPot,
                    DEFAULT_RAKE_RATE, platformRake, netWinnerPrize, details, splitPayouts
            );
            settlementCache.put(gameId, result);
            log.info("[Wallet] Settlement complete for gameId={} (prize split): GrossPot={}, PlatformRake={}, Shares={}",
                    gameId, totalGrossPot, platformRake, splitPayouts);
            return result;
        }

        // Credit Winner
        int winnerRejoins = (rejoinCounts != null) ? rejoinCounts.getOrDefault(winnerPlayerId, 0) : 0;
        BigDecimal winnerTotalPaid = isPointsBased ? stakeTier : stakeTier.multiply(BigDecimal.valueOf(1 + winnerRejoins));
        BigDecimal winnerCreditAmount;
        if (isBotWinner) {
            winnerCreditAmount = netWinnerPrize;
        } else {
            winnerCreditAmount = isPointsBased ? stakeTier.add(netWinnerPrize) : netWinnerPrize;
        }
        BigDecimal winnerNetDelta = isPointsBased ? netWinnerPrize : netWinnerPrize.subtract(winnerTotalPaid);

        if (!winnerPlayerId.startsWith("BOT_")) {
            String winKey = "WIN_" + gameId + "_" + winnerPlayerId;
            try {
                credit(winnerPlayerId, winnerCreditAmount, "GAME_WIN", winKey, gameId,
                        "Winner prize payout for " + gameId + " (" + rulesetId + ")",
                        Map.of("gameId", gameId, "grossPot", totalGrossPot, "rake", platformRake, "netPrize", netWinnerPrize));
            } catch (Exception e) {
                log.error("[Wallet] Failed to credit winner {} amount {} for gameId={}: {}",
                        winnerPlayerId, winnerCreditAmount, gameId, e.getMessage());
                failedPayouts.add(winKey);
            }
        } else {
            // Bot win goes to house treasury
            String botWinKey = "BOT_WIN_" + gameId;
            try {
                credit(PLATFORM_TREASURY, winnerCreditAmount, "BOT_HOUSE_WIN", botWinKey, gameId,
                        "House Bot win payout for " + gameId,
                        Map.of("gameId", gameId, "botId", winnerPlayerId, "amount", winnerCreditAmount));
                if (botBudgetService != null) {
                    botBudgetService.recordBotWin(winnerCreditAmount);
                }
            } catch (Exception e) {
                log.error("[Wallet] Failed to credit house bot win for gameId={}: {}", gameId, e.getMessage());
                failedPayouts.add(botWinKey);
            }
        }

        if (!failedPayouts.isEmpty()) {
            throw new IllegalStateException("Settlement of " + gameId + " incomplete, retrying: " + failedPayouts);
        }

        details.put(winnerPlayerId, new GameSettlementResult.PlayerSettlementDetail(
                winnerPlayerId, true, 0, stakeTier, BigDecimal.ZERO, BigDecimal.ZERO, netWinnerPrize, winnerNetDelta
        ));

        GameSettlementResult result = new GameSettlementResult(
                gameId, tableId, rulesetId, winnerPlayerId, stakeTier, totalGrossPot,
                DEFAULT_RAKE_RATE, platformRake, netWinnerPrize, details, null
        );

        settlementCache.put(gameId, result);
        log.info("[Wallet] Settlement complete for gameId={}: GrossPot={}, PlatformRake={}, WinnerPrize={}, WinnerNetDelta={}",
                gameId, totalGrossPot, platformRake, netWinnerPrize, winnerNetDelta);

        return result;
    }

    public GameSettlementResult getSettlement(String gameId) {
        return settlementCache.get(gameId);
    }

    public BigDecimal getPlatformTreasuryBalance() {
        return getOrCreateWallet(PLATFORM_TREASURY).getBalance();
    }

    public boolean hasTransaction(String idempotencyKey) {
        if (isPersistent()) {
            return transactionRepository.existsByIdempotencyKey(idempotencyKey);
        }
        return memoryTransactions.containsKey(idempotencyKey);
    }

    /** Most recent ledger entries for a player (capped). */
    public List<WalletTransactionDocument> getTransactions(String playerId) {
        if (isPersistent()) {
            return transactionRepository.findByPlayerIdOrderByCreatedAtDesc(playerId, PageRequest.of(0, TRANSACTION_HISTORY_LIMIT));
        }
        return memoryTransactions.values().stream()
                .filter(tx -> Objects.equals(tx.getPlayerId(), playerId))
                .sorted(Comparator.comparing(WalletTransactionDocument::getCreatedAt).reversed())
                .limit(TRANSACTION_HISTORY_LIMIT)
                .toList();
    }
}
