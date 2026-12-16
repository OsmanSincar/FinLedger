package com.finledger.financial.api;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import com.finledger.financial.AccountService;
import com.finledger.financial.FinancialQueries;
import com.finledger.financial.Money;
import com.finledger.financial.PostingService;
import com.finledger.financial.ReconciliationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class FinancialApi {
    private static final String CUSTOMER = "hasRole('CUSTOMER')";
    private static final String ADMIN = "hasRole('ADMIN')";
    private static final String OVERSIGHT = "hasAnyRole('ADMIN','AUDITOR')";
    private static final String READ = "hasAnyRole('CUSTOMER','ADMIN','AUDITOR')";
    private static final String KEY = "Idempotency-Key";
    private static final String KEY_PATTERN = "(?U)\\S{1,128}";
    private static final String AMOUNT_PATTERN = "[0-9]{1,15}(?:\\.[0-9]{1,2}0*)?";
    private static final String TRANSACTIONS = "/api/v1/transactions/";

    public record OpenAccount(@NotNull AccountService.Type type, @NotNull Money.Currency currency) {}
    public record StateChange(@NotNull AccountService.State status) {}
    public record Amount(@NotNull @Size(max = 64) @Pattern(regexp = AMOUNT_PATTERN) String amount,
                         @NotNull Money.Currency currency, @Size(max = 500) String description) {
        Money money() { return Money.parse(amount, currency.name()).positive(); }
    }
    public record Transfer(@NotNull UUID sourceAccountId, @NotNull UUID destinationAccountId,
                           @NotNull @Valid Amount money) {}
    public record Reversal(@Size(max = 500) String description) {}
    public record Created(UUID id) {}
    public record MoneyView(String amount, Money.Currency currency) {
        static MoneyView from(Money money) {
            return new MoneyView(money.amount().toPlainString(), money.currency());
        }
    }
    public record AccountView(UUID id, String accountNumber, String type, String status, MoneyView balance) {}
    public record Entry(UUID transactionId, String referenceCode, String type, String status, String direction,
                        MoneyView amount, MoneyView balanceAfter, OffsetDateTime postedAt) {}
    public record Transaction(UUID id, String referenceCode, String type, String status, MoneyView amount,
                              OffsetDateTime createdAt, OffsetDateTime postedAt) {}
    public record Receipt(UUID transactionId, String referenceCode) {}
    public record Run(UUID id, String status, int accountsChecked, int discrepanciesFound,
                      OffsetDateTime startedAt, OffsetDateTime completedAt) {
        static Run from(FinancialQueries.Run run) {
            return new Run(run.id(), run.status(), run.checked(), run.discrepancies(),
                    run.startedAt(), run.completedAt());
        }
    }
    public record Page<T>(List<T> items, int limit, int offset, boolean hasMore) {
        static <S,T> Page<T> from(List<S> rows, int limit, int offset, Function<S,T> map) {
            return new Page<>(rows.stream().limit(limit).map(map).toList(), limit, offset, rows.size() > limit);
        }
    }

    private final AccountService accounts;
    private final PostingService posting;
    private final FinancialQueries queries;
    private final ReconciliationService reconciliation;

    public FinancialApi(AccountService accounts, PostingService posting, FinancialQueries queries,
                        ReconciliationService reconciliation) {
        this.accounts = accounts;
        this.posting = posting;
        this.queries = queries;
        this.reconciliation = reconciliation;
    }

    @PostMapping("/accounts")
    @PreAuthorize(CUSTOMER)
    public ResponseEntity<Created> create(@Valid @RequestBody OpenAccount body) {
        UUID id = accounts.create(body.type(), body.currency());
        return ResponseEntity.created(URI.create("/api/v1/accounts/" + id)).body(new Created(id));
    }

    @GetMapping("/accounts/{id}")
    @PreAuthorize(READ)
    public AccountView account(@PathVariable UUID id) {
        var account = queries.account(id);
        return new AccountView(account.id(), account.number(), account.type(), account.status(), MoneyView.from(account.balance()));
    }

    @PatchMapping("/accounts/{id}/status")
    @PreAuthorize(ADMIN)
    public ResponseEntity<Void> state(@PathVariable UUID id, @Valid @RequestBody StateChange body) {
        accounts.changeState(id, body.status());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/accounts/{id}/balance")
    @PreAuthorize(READ)
    public MoneyView balance(@PathVariable UUID id) {
        return MoneyView.from(accounts.balance(id));
    }

    @GetMapping("/accounts/{id}/transactions")
    @PreAuthorize(READ)
    public Page<Entry> history(@PathVariable UUID id,
                               @RequestParam(defaultValue = "20") @Min(1) @Max(99) int limit,
                               @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int offset) {
        return Page.from(accounts.history(id, limit + 1, offset), limit, offset,
                e -> new Entry(e.transactionId(), e.reference(), e.type(), e.status(), e.direction(),
                        MoneyView.from(e.amount()), MoneyView.from(e.balanceAfter()), e.postedAt()));
    }

    @PostMapping("/accounts/{id}/opening-funding")
    @PreAuthorize(ADMIN)
    public ResponseEntity<Receipt> opening(@PathVariable UUID id, @RequestHeader(KEY) @Pattern(regexp = KEY_PATTERN) String key,
                                           @Valid @RequestBody Amount body) {
        return receipt(posting.opening(key, id, body.money(), body.description()));
    }

    @PostMapping("/accounts/{id}/deposits")
    @PreAuthorize(ADMIN)
    public ResponseEntity<Receipt> deposit(@PathVariable UUID id, @RequestHeader(KEY) @Pattern(regexp = KEY_PATTERN) String key,
                                           @Valid @RequestBody Amount body) {
        return receipt(posting.deposit(key, id, body.money(), body.description()));
    }

    @PostMapping("/accounts/{id}/withdrawals")
    @PreAuthorize(ADMIN)
    public ResponseEntity<Receipt> withdraw(@PathVariable UUID id, @RequestHeader(KEY) @Pattern(regexp = KEY_PATTERN) String key,
                                            @Valid @RequestBody Amount body) {
        return receipt(posting.withdraw(key, id, body.money(), body.description()));
    }

    @PostMapping("/transfers")
    @PreAuthorize(CUSTOMER)
    public ResponseEntity<Receipt> transfer(@RequestHeader(KEY) @Pattern(regexp = KEY_PATTERN) String key,
                                            @Valid @RequestBody Transfer body) {
        return receipt(posting.transfer(key, body.sourceAccountId(), body.destinationAccountId(),
                body.money().money(), body.money().description()));
    }

    @GetMapping("/transactions/{id}")
    @PreAuthorize(READ)
    public Transaction transaction(@PathVariable UUID id) {
        var transaction = queries.transaction(id);
        return new Transaction(id, transaction.reference(), transaction.type(), transaction.status(),
                MoneyView.from(transaction.amount()), transaction.createdAt(), transaction.postedAt());
    }

    @PostMapping("/transactions/{id}/reversals")
    @PreAuthorize(ADMIN)
    public ResponseEntity<Receipt> reverse(@PathVariable UUID id, @RequestHeader(KEY) @Pattern(regexp = KEY_PATTERN) String key,
                                           @Valid @RequestBody(required = false) Reversal body) {
        return receipt(posting.reverse(key, id, body == null ? null : body.description()));
    }

    @GetMapping("/reconciliation/runs")
    @PreAuthorize(OVERSIGHT)
    public Page<Run> runs(@RequestParam(defaultValue = "20") @Min(1) @Max(99) int limit,
                          @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int offset) {
        return Page.from(queries.runs(limit + 1, offset), limit, offset, Run::from);
    }

    @GetMapping("/reconciliation/runs/{id}")
    @PreAuthorize(OVERSIGHT)
    public Run run(@PathVariable UUID id) {
        return Run.from(queries.run(id));
    }

    @PostMapping("/reconciliation/runs")
    @PreAuthorize(OVERSIGHT)
    public ResponseEntity<Run> reconcile() {
        var run = queries.run(reconciliation.run().id());
        return ResponseEntity.created(URI.create("/api/v1/reconciliation/runs/" + run.id())).body(Run.from(run));
    }

    private ResponseEntity<Receipt> receipt(PostingService.Result result) {
        if (result.status() != 201) throw new FinancialApiErrors.Rejected(result.status(), result.error(), result.transactionId());
        return ResponseEntity.created(URI.create(TRANSACTIONS + result.transactionId()))
                .body(new Receipt(result.transactionId(), result.referenceCode()));
    }
}
