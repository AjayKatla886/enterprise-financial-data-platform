package com.financialplatform.account.service;

import com.financialplatform.account.dto.AccountTransferRequest;
import com.financialplatform.account.dto.AccountTransferResponse;
import com.financialplatform.account.dto.BalanceOperationRequest;
import com.financialplatform.account.dto.BalanceOperationResponse;
import com.financialplatform.account.entity.Account;
import com.financialplatform.account.entity.AccountStatus;
import com.financialplatform.account.entity.BalanceOperation;
import com.financialplatform.account.entity.BalanceOperationType;
import com.financialplatform.account.exception.AccountBusinessException;
import com.financialplatform.account.repository.AccountRepository;
import com.financialplatform.account.repository.BalanceOperationRepository;
import com.financialplatform.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.financialplatform.account.specification.BalanceOperationSpecification;
import com.financialplatform.common.response.PageResponse;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import com.financialplatform.account.dto.AccountStatementResponse;
import com.financialplatform.account.entity.AccountHoldStatus;
import com.financialplatform.account.repository.AccountHoldRepository;

import java.time.temporal.ChronoUnit;
import java.util.Optional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;

@Slf4j
@Service
@RequiredArgsConstructor
public class BalanceOperationService {

    private static final int MAX_OPERATION_REFERENCE_LENGTH = 150;
    private static final int MAX_TRANSFER_REFERENCE_LENGTH = 143;
    private static final long MAX_STATEMENT_PERIOD_DAYS = 366;

    private final AccountRepository accountRepository;
    private final BalanceOperationRepository balanceOperationRepository;
    private final AccountHoldRepository accountHoldRepository;

    @Transactional
    public BalanceOperation applyBalanceOperation(
            Long accountId,
            String operationReference,
            BalanceOperationRequest request) {

        String normalizedOperationReference =
                validateAndNormalizeOperationReference(
                        operationReference,
                        MAX_OPERATION_REFERENCE_LENGTH
                );

        Account account = accountRepository
                .findByIdForUpdate(accountId)
                .orElseThrow(() -> accountNotFound(accountId));

        String requestHash =
                generateRequestHash(
                        accountId,
                        request
                );

        BalanceOperation existingOperation =
                balanceOperationRepository
                        .findByOperationReference(
                                normalizedOperationReference
                        )
                        .orElse(null);

        if (existingOperation != null) {

            validateExistingOperation(
                    existingOperation,
                    requestHash
            );

            log.info(
                    "Returning existing balance operation. "
                            + "operationReference={}, accountId={}",
                    normalizedOperationReference,
                    accountId
            );

            return existingOperation;
        }

        validateAccountStatus(account);
        validateSupportedOperation(request.operationType());

        BigDecimal balanceBefore =
                account.getBalance();

        BigDecimal balanceAfter =
                calculateBalanceAfter(
                        accountId,
                        balanceBefore,
                        request.operationType(),
                        request.amount()
                );

        LocalDateTime now = LocalDateTime.now();

        if (request.operationType() == BalanceOperationType.DEBIT) {
            validateAvailableFunds(account, request.amount(), now);
        }

        account.setBalance(balanceAfter);
        account.setUpdatedAt(now);

        BalanceOperation operation =
                buildBalanceOperation(
                        normalizedOperationReference,
                        request.transactionReference().trim(),
                        accountId,
                        request.operationType(),
                        request.amount(),
                        balanceBefore,
                        balanceAfter,
                        requestHash,
                        request.description(),
                        now
                );

        BalanceOperation savedOperation =
                balanceOperationRepository.save(operation);

        log.info(
                "Account balance operation completed. "
                        + "accountId={}, operationReference={}, "
                        + "operationType={}, amount={}, "
                        + "balanceBefore={}, balanceAfter={}",
                accountId,
                normalizedOperationReference,
                request.operationType(),
                request.amount(),
                balanceBefore,
                balanceAfter
        );

        return savedOperation;
    }

    @Transactional
    public AccountTransferResponse applyTransfer(
            String operationReference,
            AccountTransferRequest request) {

        String normalizedOperationReference =
                validateAndNormalizeOperationReference(
                        operationReference,
                        MAX_TRANSFER_REFERENCE_LENGTH
                );

        if (request.sourceAccountId()
                .equals(request.targetAccountId())) {

            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "Source and target accounts must be different"
            );
        }

        String debitOperationReference =
                normalizedOperationReference + "-debit";

        String creditOperationReference =
                normalizedOperationReference + "-credit";

        /*
         * Both transfers 21 -> 22 and 22 -> 21 lock the rows
         * in the same order. This prevents database deadlocks.
         */
        Long firstAccountId = Math.min(
                request.sourceAccountId(),
                request.targetAccountId()
        );

        Long secondAccountId = Math.max(
                request.sourceAccountId(),
                request.targetAccountId()
        );

        Account firstLockedAccount =
                accountRepository
                        .findByIdForUpdate(firstAccountId)
                        .orElseThrow(() ->
                                accountNotFound(firstAccountId)
                        );

        Account secondLockedAccount =
                accountRepository
                        .findByIdForUpdate(secondAccountId)
                        .orElseThrow(() ->
                                accountNotFound(secondAccountId)
                        );

        Account sourceAccount =
                firstLockedAccount.getAccountId()
                        .equals(request.sourceAccountId())
                        ? firstLockedAccount
                        : secondLockedAccount;

        Account targetAccount =
                firstLockedAccount.getAccountId()
                        .equals(request.targetAccountId())
                        ? firstLockedAccount
                        : secondLockedAccount;

        BalanceOperationRequest debitRequest =
                new BalanceOperationRequest(
                        request.transactionReference(),
                        BalanceOperationType.DEBIT,
                        request.amount(),
                        request.description()
                );

        BalanceOperationRequest creditRequest =
                new BalanceOperationRequest(
                        request.transactionReference(),
                        BalanceOperationType.CREDIT,
                        request.amount(),
                        request.description()
                );

        String debitRequestHash =
                generateRequestHash(
                        request.sourceAccountId(),
                        debitRequest
                );

        String creditRequestHash =
                generateRequestHash(
                        request.targetAccountId(),
                        creditRequest
                );

        BalanceOperation existingDebit =
                balanceOperationRepository
                        .findByOperationReference(
                                debitOperationReference
                        )
                        .orElse(null);

        BalanceOperation existingCredit =
                balanceOperationRepository
                        .findByOperationReference(
                                creditOperationReference
                        )
                        .orElse(null);

        /*
         * A successful retry must find both ledger records.
         */
        if (existingDebit != null
                && existingCredit != null) {

            validateExistingOperation(
                    existingDebit,
                    debitRequestHash
            );

            validateExistingOperation(
                    existingCredit,
                    creditRequestHash
            );

            log.info(
                    "Returning existing atomic transfer. "
                            + "transactionReference={}, "
                            + "sourceAccountId={}, targetAccountId={}",
                    request.transactionReference(),
                    request.sourceAccountId(),
                    request.targetAccountId()
            );

            return buildTransferResponse(
                    request.transactionReference(),
                    existingDebit,
                    existingCredit
            );
        }

        /*
         * Because both records are inserted in one database transaction,
         * finding only one indicates an inconsistent or conflicting key.
         */
        if (existingDebit != null
                || existingCredit != null) {

            throw new AccountBusinessException(
                    ErrorCode.BALANCE_OPERATION_IDEMPOTENCY_CONFLICT,
                    "Transfer operation reference has an incomplete "
                            + "or conflicting ledger state"
            );
        }

        validateAccountStatus(sourceAccount);
        validateAccountStatus(targetAccount);

        BigDecimal sourceBalanceBefore =
                sourceAccount.getBalance();

        BigDecimal sourceBalanceAfter =
                calculateBalanceAfter(
                        sourceAccount.getAccountId(),
                        sourceBalanceBefore,
                        BalanceOperationType.DEBIT,
                        request.amount()
                );

        BigDecimal targetBalanceBefore =
                targetAccount.getBalance();

        BigDecimal targetBalanceAfter =
                calculateBalanceAfter(
                        targetAccount.getAccountId(),
                        targetBalanceBefore,
                        BalanceOperationType.CREDIT,
                        request.amount()
                );

        LocalDateTime now = LocalDateTime.now();

        validateAvailableFunds(sourceAccount, request.amount(), now);

        sourceAccount.setBalance(sourceBalanceAfter);
        sourceAccount.setUpdatedAt(now);

        targetAccount.setBalance(targetBalanceAfter);
        targetAccount.setUpdatedAt(now);

        BalanceOperation debitOperation =
                buildBalanceOperation(
                        debitOperationReference,
                        request.transactionReference().trim(),
                        sourceAccount.getAccountId(),
                        BalanceOperationType.DEBIT,
                        request.amount(),
                        sourceBalanceBefore,
                        sourceBalanceAfter,
                        debitRequestHash,
                        request.description(),
                        now
                );

        BalanceOperation creditOperation =
                buildBalanceOperation(
                        creditOperationReference,
                        request.transactionReference().trim(),
                        targetAccount.getAccountId(),
                        BalanceOperationType.CREDIT,
                        request.amount(),
                        targetBalanceBefore,
                        targetBalanceAfter,
                        creditRequestHash,
                        request.description(),
                        now
                );

        BalanceOperation savedDebit =
                balanceOperationRepository
                        .save(debitOperation);

        BalanceOperation savedCredit =
                balanceOperationRepository
                        .save(creditOperation);

        log.info(
                "Atomic account transfer completed. "
                        + "transactionReference={}, "
                        + "sourceAccountId={}, targetAccountId={}, "
                        + "amount={}, sourceBalanceAfter={}, "
                        + "targetBalanceAfter={}",
                request.transactionReference(),
                sourceAccount.getAccountId(),
                targetAccount.getAccountId(),
                request.amount(),
                sourceBalanceAfter,
                targetBalanceAfter
        );

        return buildTransferResponse(
                request.transactionReference(),
                savedDebit,
                savedCredit
        );
    }

    @Transactional(readOnly = true)
    public BalanceOperation getByOperationReference(
            String operationReference) {

        String normalizedOperationReference =
                validateAndNormalizeOperationReference(
                        operationReference,
                        MAX_OPERATION_REFERENCE_LENGTH
                );

        return balanceOperationRepository
                .findByOperationReference(
                        normalizedOperationReference
                )
                .orElseThrow(() ->
                        new AccountBusinessException(
                                ErrorCode.BALANCE_OPERATION_NOT_FOUND,
                                "Balance operation not found with reference: "
                                        + normalizedOperationReference
                        )
                );
    }

    @Transactional(readOnly = true)
    public PageResponse<BalanceOperationResponse>
    getAccountBalanceOperations(
            Long accountId,
            BalanceOperationType operationType,
            LocalDateTime fromDate,
            LocalDateTime toDate,
            Pageable pageable) {

        validateBalanceHistoryRequest(
                accountId,
                fromDate,
                toDate,
                pageable
        );

        /*
         * Confirm that the account exists before searching its ledger.
         * This distinguishes an unknown account from an account that
         * exists but has no balance operations.
         */
        if (!accountRepository.existsById(accountId)) {
            throw accountNotFound(accountId);
        }

        Page<BalanceOperation> operationPage =
                balanceOperationRepository.findAll(
                        BalanceOperationSpecification.withFilters(
                                accountId,
                                operationType,
                                fromDate,
                                toDate
                        ),
                        pageable
                );

        Page<BalanceOperationResponse> responsePage =
                operationPage.map(
                        BalanceOperationResponse::from
                );

        log.info(
                "Account balance history retrieved. "
                        + "accountId={}, operationType={}, "
                        + "fromDate={}, toDate={}, page={}, size={}, "
                        + "totalElements={}",
                accountId,
                operationType,
                fromDate,
                toDate,
                pageable.getPageNumber(),
                pageable.getPageSize(),
                responsePage.getTotalElements()
        );

        return new PageResponse<>(
                responsePage.getContent(),
                responsePage.getNumber(),
                responsePage.getSize(),
                responsePage.getTotalElements(),
                responsePage.getTotalPages(),
                responsePage.isFirst(),
                responsePage.isLast()
        );
    }

    @Transactional(readOnly = true)
    public AccountStatementResponse getAccountStatement(
            Long accountId,
            LocalDateTime fromDate,
            LocalDateTime toDate,
            Pageable pageable) {

        validateStatementRequest(
                accountId,
                fromDate,
                toDate,
                pageable
        );

        Account account = accountRepository
                .findById(accountId)
                .orElseThrow(() -> accountNotFound(accountId));

        Optional<BalanceOperation> firstOperationInPeriod =
                balanceOperationRepository
                        .findFirstByAccountIdAndCreatedAtBetweenOrderByCreatedAtAscBalanceOperationIdAsc(
                                accountId,
                                fromDate,
                                toDate
                        );

        Optional<BalanceOperation> lastOperationInPeriod =
                balanceOperationRepository
                        .findFirstByAccountIdAndCreatedAtBetweenOrderByCreatedAtDescBalanceOperationIdDesc(
                                accountId,
                                fromDate,
                                toDate
                        );

        Optional<BalanceOperation> operationBeforePeriod =
                balanceOperationRepository
                        .findFirstByAccountIdAndCreatedAtLessThanOrderByCreatedAtDescBalanceOperationIdDesc(
                                accountId,
                                fromDate
                        );

        BigDecimal openingBalance =
                determineOpeningBalance(
                        firstOperationInPeriod,
                        operationBeforePeriod
                );

        BigDecimal closingBalance =
                lastOperationInPeriod
                        .map(BalanceOperation::getBalanceAfter)
                        .orElse(openingBalance);

        BigDecimal totalCredits =
                defaultAmount(
                        balanceOperationRepository
                                .sumAmountByAccountAndTypeAndPeriod(
                                        accountId,
                                        BalanceOperationType.CREDIT,
                                        fromDate,
                                        toDate
                                )
                );

        BigDecimal totalDebits =
                defaultAmount(
                        balanceOperationRepository
                                .sumAmountByAccountAndTypeAndPeriod(
                                        accountId,
                                        BalanceOperationType.DEBIT,
                                        fromDate,
                                        toDate
                                )
                );

        long creditCount =
                balanceOperationRepository
                        .countByAccountAndTypeAndPeriod(
                                accountId,
                                BalanceOperationType.CREDIT,
                                fromDate,
                                toDate
                        );

        long debitCount =
                balanceOperationRepository
                        .countByAccountAndTypeAndPeriod(
                                accountId,
                                BalanceOperationType.DEBIT,
                                fromDate,
                                toDate
                        );

        Page<BalanceOperation> operationPage =
                balanceOperationRepository.findAll(
                        BalanceOperationSpecification.withFilters(
                                accountId,
                                null,
                                fromDate,
                                toDate
                        ),
                        pageable
                );

        Page<BalanceOperationResponse> responsePage =
                operationPage.map(
                        BalanceOperationResponse::from
                );

        PageResponse<BalanceOperationResponse> operations =
                new PageResponse<>(
                        responsePage.getContent(),
                        responsePage.getNumber(),
                        responsePage.getSize(),
                        responsePage.getTotalElements(),
                        responsePage.getTotalPages(),
                        responsePage.isFirst(),
                        responsePage.isLast()
                );

        validateStatementBalanceEquation(
                openingBalance,
                totalCredits,
                totalDebits,
                closingBalance
        );

        log.info(
                "Account statement generated. "
                        + "accountId={}, fromDate={}, toDate={}, "
                        + "openingBalance={}, closingBalance={}, "
                        + "totalCredits={}, totalDebits={}, "
                        + "creditCount={}, debitCount={}",
                accountId,
                fromDate,
                toDate,
                openingBalance,
                closingBalance,
                totalCredits,
                totalDebits,
                creditCount,
                debitCount
        );

        return new AccountStatementResponse(
                account.getAccountId(),
                account.getAccountNumber(),
                account.getAccountType().name(),
                fromDate,
                toDate,
                openingBalance,
                closingBalance,
                totalCredits,
                totalDebits,
                creditCount,
                debitCount,
                operations
        );
    }

    private void validateBalanceHistoryRequest(
            Long accountId,
            LocalDateTime fromDate,
            LocalDateTime toDate,
            Pageable pageable) {

        if (accountId == null || accountId <= 0) {
            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "Account ID must be greater than zero"
            );
        }

        if (fromDate != null
                && toDate != null
                && fromDate.isAfter(toDate)) {

            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "fromDate must not be after toDate"
            );
        }

        if (pageable == null) {
            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "Pagination information is required"
            );
        }
    }

    private BalanceOperation buildBalanceOperation(
            String operationReference,
            String transactionReference,
            Long accountId,
            BalanceOperationType operationType,
            BigDecimal amount,
            BigDecimal balanceBefore,
            BigDecimal balanceAfter,
            String requestHash,
            String description,
            LocalDateTime createdAt) {

        return BalanceOperation.builder()
                .operationReference(operationReference)
                .transactionReference(transactionReference)
                .accountId(accountId)
                .operationType(operationType)
                .amount(amount)
                .balanceBefore(balanceBefore)
                .balanceAfter(balanceAfter)
                .requestHash(requestHash)
                .description(
                        normalizeDescription(description)
                )
                .createdAt(createdAt)
                .build();
    }

    private AccountTransferResponse buildTransferResponse(
            String transactionReference,
            BalanceOperation debitOperation,
            BalanceOperation creditOperation) {

        return new AccountTransferResponse(
                transactionReference,
                BalanceOperationResponse.from(
                        debitOperation
                ),
                BalanceOperationResponse.from(
                        creditOperation
                )
        );
    }

    private void validateExistingOperation(
            BalanceOperation existingOperation,
            String requestHash) {

        if (!existingOperation
                .getRequestHash()
                .equals(requestHash)) {

            throw new AccountBusinessException(
                    ErrorCode.BALANCE_OPERATION_IDEMPOTENCY_CONFLICT,
                    "Operation reference was already used "
                            + "with different request data"
            );
        }
    }

    private BigDecimal calculateBalanceAfter(
            Long accountId,
            BigDecimal balanceBefore,
            BalanceOperationType operationType,
            BigDecimal amount) {

        if (operationType
                == BalanceOperationType.DEBIT) {

            if (balanceBefore.compareTo(amount) < 0) {

                throw new AccountBusinessException(
                        ErrorCode.INSUFFICIENT_FUNDS,
                        "Insufficient funds for account ID: "
                                + accountId
                );
            }

            return balanceBefore.subtract(amount);
        }

        if (operationType
                == BalanceOperationType.CREDIT) {

            return balanceBefore.add(amount);
        }

        throw new AccountBusinessException(
                ErrorCode.INVALID_REQUEST,
                "Unsupported balance operation type: "
                        + operationType
        );
    }

    private void validateAccountStatus(
            Account account) {

        if (account.getAccountStatus()
                != AccountStatus.ACTIVE) {

            throw new AccountBusinessException(
                    ErrorCode.INVALID_ACCOUNT_STATE,
                    "Balance operation requires an active account. "
                            + "accountId="
                            + account.getAccountId()
            );
        }
    }

    private void validateSupportedOperation(
            BalanceOperationType operationType) {

        if (operationType
                == BalanceOperationType.REVERSAL) {

            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "Direct REVERSAL operations are not supported"
            );
        }
    }

    private String validateAndNormalizeOperationReference(
            String operationReference,
            int maximumLength) {

        if (operationReference == null
                || operationReference.isBlank()) {

            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "Operation-Reference header is required"
            );
        }

        String normalizedReference =
                operationReference.trim();

        if (normalizedReference.length()
                > maximumLength) {

            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "Operation-Reference must not exceed "
                            + maximumLength
                            + " characters"
            );
        }

        return normalizedReference;
    }

    private String generateRequestHash(
            Long accountId,
            BalanceOperationRequest request) {

        String canonicalRequest = String.join(
                "|",
                accountId.toString(),
                request.transactionReference().trim(),
                request.operationType().name(),
                normalizeAmount(request.amount()),
                normalizeDescription(request.description())
        );

        try {
            MessageDigest digest =
                    MessageDigest.getInstance("SHA-256");

            byte[] hash = digest.digest(
                    canonicalRequest.getBytes(
                            StandardCharsets.UTF_8
                    )
            );

            return HexFormat.of().formatHex(hash);

        } catch (NoSuchAlgorithmException ex) {

            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable",
                    ex
            );
        }
    }

    private String normalizeAmount(
            BigDecimal amount) {

        return amount.stripTrailingZeros()
                .toPlainString();
    }

    private String normalizeDescription(
            String description) {

        if (description == null) {
            return "";
        }

        return description.trim();
    }

    private AccountBusinessException accountNotFound(
            Long accountId) {

        return new AccountBusinessException(
                ErrorCode.ACCOUNT_NOT_FOUND,
                "Account not found with ID: "
                        + accountId
        );
    }

    private void validateStatementRequest(
            Long accountId,
            LocalDateTime fromDate,
            LocalDateTime toDate,
            Pageable pageable) {

        if (accountId == null || accountId <= 0) {
            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "Account ID must be greater than zero"
            );
        }

        if (fromDate == null) {
            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "fromDate is required"
            );
        }

        if (toDate == null) {
            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "toDate is required"
            );
        }

        if (fromDate.isAfter(toDate)) {
            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "fromDate must not be after toDate"
            );
        }

        long statementPeriodDays =
                ChronoUnit.DAYS.between(
                        fromDate.toLocalDate(),
                        toDate.toLocalDate()
                );

        if (statementPeriodDays > MAX_STATEMENT_PERIOD_DAYS) {
            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "Statement period must not exceed "
                            + MAX_STATEMENT_PERIOD_DAYS
                            + " days"
            );
        }

        if (pageable == null) {
            throw new AccountBusinessException(
                    ErrorCode.INVALID_REQUEST,
                    "Pagination information is required"
            );
        }
    }

    private BigDecimal determineOpeningBalance(
            Optional<BalanceOperation> firstOperationInPeriod,
            Optional<BalanceOperation> operationBeforePeriod) {

        if (firstOperationInPeriod.isPresent()) {
            return firstOperationInPeriod
                    .get()
                    .getBalanceBefore();
        }

        return operationBeforePeriod
                .map(BalanceOperation::getBalanceAfter)
                .orElse(BigDecimal.ZERO);
    }

    private BigDecimal defaultAmount(
            BigDecimal amount) {

        return amount == null
                ? BigDecimal.ZERO
                : amount;
    }

    private void validateStatementBalanceEquation(
            BigDecimal openingBalance,
            BigDecimal totalCredits,
            BigDecimal totalDebits,
            BigDecimal closingBalance) {

        BigDecimal calculatedClosingBalance =
                openingBalance
                        .add(totalCredits)
                        .subtract(totalDebits);

        if (calculatedClosingBalance
                .compareTo(closingBalance) != 0) {

            log.error(
                    "Account statement ledger mismatch. "
                            + "openingBalance={}, totalCredits={}, "
                            + "totalDebits={}, expectedClosingBalance={}, "
                            + "actualClosingBalance={}",
                    openingBalance,
                    totalCredits,
                    totalDebits,
                    calculatedClosingBalance,
                    closingBalance
            );

            throw new IllegalStateException(
                    "Account statement ledger is inconsistent"
            );
        }
    }

    private void validateAvailableFunds(
            Account account,
            BigDecimal amount,
            LocalDateTime now) {

        BigDecimal heldAmount = defaultAmount(
                accountHoldRepository.sumActiveHoldAmount(
                        account.getAccountId(),
                        AccountHoldStatus.ACTIVE,
                        now
                )
        );

        BigDecimal availableBalance = account.getBalance().subtract(heldAmount);

        if (availableBalance.compareTo(amount) < 0) {
            throw new AccountBusinessException(
                    ErrorCode.INSUFFICIENT_AVAILABLE_BALANCE,
                    "Insufficient available balance for account ID: "
                            + account.getAccountId()
            );
        }
    }

}
