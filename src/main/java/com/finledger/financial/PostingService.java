package com.finledger.financial;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

import com.finledger.observability.RequestCorrelation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class PostingService {
    public record Result(int status, UUID transactionId, String referenceCode, String error) {
        static Result rejected(int status, String error) {
            return new Result(status, null, null, error);
        }
    }

    private final FinancialWork work;
    private final FinancialAccess access;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    PostingService(FinancialWork work, FinancialAccess access, JdbcTemplate jdbc, ObjectMapper json) {
        this.work = work;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    public Result transfer(String key, UUID from, UUID to, Money amount, String description) {
        if (Objects.requireNonNull(from).equals(Objects.requireNonNull(to))) {
            throw new IllegalArgumentException("Distinct accounts required");
        }
        return submit("TRANSFER", key, from, to, amount.positive(), null, description);
    }

    public Result opening(String key, UUID to, Money amount, String description) {
        return submit("OPENING_FUNDING", key, null, Objects.requireNonNull(to), amount.positive(), null, description);
    }

    public Result deposit(String key, UUID to, Money amount, String description) {
        return submit("SIMULATED_DEPOSIT", key, null, Objects.requireNonNull(to), amount.positive(), null, description);
    }

    public Result withdraw(String key, UUID from, Money amount, String description) {
        return submit("SIMULATED_WITHDRAWAL", key, Objects.requireNonNull(from), null, amount.positive(), null, description);
    }

    public Result reverse(String key, UUID original, String description) {
        return submit("REVERSAL", key, null, null, null, Objects.requireNonNull(original), description);
    }

    private Result submit(String operation, String key, UUID from, UUID to, Money amount, UUID original, String description) {
        String memo = description == null ? "" : description.strip();
        if (key == null || !key.matches("(?U)\\S{1,128}") || memo.length() > 500) {
            throw new IllegalArgumentException("Invalid idempotency key or description");
        }
        String reference = "TXN-" + UUID.randomUUID();
        var sample = work.startMeasurement();
        String trace = RequestCorrelation.currentOrNew();
        Result result = null;
        try {
            result = execute(operation, key, from, to, amount, original, memo, reference, trace);
            return result;
        } finally {
            boolean replay = result != null && result.referenceCode() != null && !reference.equals(result.referenceCode());
            work.recordPosting(sample, operation, outcome(result), replay, trace);
        }
    }

    private String outcome(Result result) {
        if (result == null) return "error";
        if ("INSUFFICIENT_FUNDS".equals(result.error())) return "insufficient_funds";
        if ("IDEMPOTENCY_KEY_CONFLICT".equals(result.error())) return "idempotency_conflict";
        if ("ALREADY_REVERSED".equals(result.error())) return "already_reversed";
        return switch (result.status()) {
            case 201 -> "success";
            case 400 -> "invalid";
            case 403 -> "forbidden";
            case 422 -> "rejected";
            case 503 -> "unavailable";
            default -> "error";
        };
    }

    private Result execute(String operation, String key, UUID from, UUID to, Money amount, UUID original,
                           String memo, String reference, String correlationId) {
        try {
            return work.run(correlationId, (actor, trace) -> {
                if (operation.equals("TRANSFER")) {
                    access.require(actor, "CUSTOMER");
                    access.requireOwner(actor, from);
                } else {
                    access.require(actor, "ADMIN");
                }
                String response;
                if (original != null) {
                    requireResource("select exists(select from ledger.financial_transactions where id=?)", original);
                    response = jdbc.queryForObject("""
                            select ledger.post_reversal_transaction(?,?,?,?,?,?,?,null)::text
                            """, String.class, actor, key, digest("REVERSAL|" + original + "|" + memo),
                            reference, original, memo, trace);
                } else {
                    if (from != null && !operation.equals("TRANSFER")) requireAccount(from);
                    if (to != null) requireAccount(to);
                    String currency = amount.currency().name();
                    UUID debit = from == null ? reserve(currency) : from;
                    UUID credit = to == null ? reserve(currency) : to;
                    String fingerprint = digest(operation + "|" + debit + "|" + credit + "|" + currency
                            + "|" + amount.amount().toPlainString() + "|" + memo);
                    response = jdbc.queryForObject("""
                            select ledger.post_financial_transaction(?,?,?,?,?,?,?,?,?,?,?,null)::text
                            """, String.class, actor, key, fingerprint, reference, operation, debit, credit,
                            currency, amount.amount(), memo, trace);
                }
                return json.readValue(response, Result.class);
            });
        } catch (AccessDeniedException denied) {
            return Result.rejected(403, "FORBIDDEN");
        } catch (RuntimeException error) {
            String state = FinancialWork.sqlState(error);
            if (state.startsWith("08")) return Result.rejected(503, "UNAVAILABLE");
            return switch (state) {
                case "FL409" -> Result.rejected(409, "IDEMPOTENCY_KEY_CONFLICT");
                case "FL410" -> Result.rejected(409, "ALREADY_REVERSED");
                case "22023" -> Result.rejected(400, "INVALID_POSTING");
                case "23514" -> Result.rejected(422, "CONSTRAINT_VIOLATION");
                case "40P01", "55P03", "57014" -> Result.rejected(503, "UNAVAILABLE");
                default -> throw error;
            };
        }
    }

    private void requireAccount(UUID account) {
        requireResource("select exists(select from ledger.accounts where id=?)", account);
    }

    private void requireResource(String sql, UUID id) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, id))) {
            throw new FinancialResourceException();
        }
    }

    private UUID reserve(String currency) {
        return jdbc.queryForObject("""
                select id from ledger.accounts where account_type='SYSTEM_RESERVE' and currency_code=?
                """, UUID.class, currency);
    }

    static String digest(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
