package com.example.moneymarket.service;

import com.example.moneymarket.entity.AcctBal;
import com.example.moneymarket.entity.GLBalance;
import com.example.moneymarket.entity.CustAcctMaster;
import com.example.moneymarket.entity.OFAcctMaster;
import com.example.moneymarket.entity.TranTable.DrCrFlag;
import com.example.moneymarket.exception.ResourceNotFoundException;
import com.example.moneymarket.repository.AcctBalRepository;
import com.example.moneymarket.repository.CustAcctMasterRepository;
import com.example.moneymarket.repository.OFAcctMasterRepository;
import com.example.moneymarket.repository.GLBalanceRepository;
import com.example.moneymarket.repository.TranTableRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.retry.annotation.Retryable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Service for managing account and GL balances
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BalanceService {

    private final AcctBalRepository acctBalRepository;
    private final CustAcctMasterRepository custAcctMasterRepository;
    private final OFAcctMasterRepository ofAcctMasterRepository;
    private final GLBalanceRepository glBalanceRepository;
    private final TranTableRepository tranTableRepository;
    private final SystemDateService systemDateService;
    private final AccountBalanceUpdateService accountBalanceUpdateService;

    /**
     * Update account balance for a transaction with pessimistic locking to prevent races
     * 
     * @param accountNo The account number
     * @param drCrFlag The debit/credit flag
     * @param amount The transaction amount
     * @return The updated balance
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    @Retryable(retryFor = {Exception.class}, maxAttempts = 3)
    public BigDecimal updateAccountBalance(String accountNo, DrCrFlag drCrFlag, BigDecimal amount) {
        // Get the latest account balance record with lock
        AcctBal balance = acctBalRepository.findLatestByAccountNo(accountNo)
                .orElseThrow(() -> new ResourceNotFoundException("Account Balance", "Account Number", accountNo));

        BigDecimal oldBalance = balance.getCurrentBalance();
        BigDecimal newBalance;

        // Update balance based on debit/credit flag
        if (drCrFlag == DrCrFlag.D) {
            newBalance = oldBalance.add(amount); // Debit increases asset accounts
        } else {
            newBalance = oldBalance.subtract(amount); // Credit decreases asset accounts
        }

        // Update balance
        balance.setCurrentBalance(newBalance);
        balance.setAvailableBalance(newBalance); // In this simple implementation, current = available
        // Replaced device-based date/time with System_Date (SystemDateService) - CBS Compliance Fix
        balance.setLastUpdated(systemDateService.getSystemDateTime());

        // Save updated balance
        acctBalRepository.save(balance);

        log.info("Account balance updated for account {}: {} {} {} = {}", 
                accountNo, oldBalance, drCrFlag, amount, newBalance);

        return newBalance;
    }

    /**
     * Update GL balance for a transaction with pessimistic locking to prevent races
     * 
     * @param glNum The GL number
     * @param drCrFlag The debit/credit flag
     * @param amount The transaction amount
     * @return The updated balance
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    @Retryable(retryFor = {Exception.class}, maxAttempts = 3)
    public BigDecimal updateGLBalance(String glNum, DrCrFlag drCrFlag, BigDecimal amount) {
        // Get GL balance with lock
        GLBalance balance = glBalanceRepository.findByGlNumWithLock(glNum)
                .orElseThrow(() -> new ResourceNotFoundException("GL Balance", "GL Number", glNum));

        BigDecimal oldBalance = balance.getCurrentBalance();
        BigDecimal newBalance;

        // Update balance based on debit/credit flag
        if (drCrFlag == DrCrFlag.D) {
            newBalance = oldBalance.add(amount); // Debit increases asset accounts
        } else {
            newBalance = oldBalance.subtract(amount); // Credit decreases asset accounts
        }

        // Update balance
        balance.setCurrentBalance(newBalance);
        // Replaced device-based date/time with System_Date (SystemDateService) - CBS Compliance Fix
        balance.setLastUpdated(systemDateService.getSystemDateTime());

        // Save updated balance
        glBalanceRepository.save(balance);

        log.info("GL balance updated for GL {}: {} {} {} = {}", 
                glNum, oldBalance, drCrFlag, amount, newBalance);

        return newBalance;
    }

    /**
     * Get current account balance
     * 
     * @param accountNo The account number
     * @return The account balance
     */
    public BigDecimal getAccountBalance(String accountNo) {
        return acctBalRepository.findLatestByAccountNo(accountNo)
                .map(AcctBal::getCurrentBalance)
                .orElse(BigDecimal.ZERO);
    }

    /**
     * Get computed available balance for an account
     * Formula: Balance = Opening_Bal + SUM(Credits) - SUM(Debits) from tran_table
     * 
     * @param accountNo The account number
     * @return The computed balance DTO
     */
    @Transactional(readOnly = true)
    public com.example.moneymarket.dto.AccountBalanceDTO getComputedAccountBalance(String accountNo) {
        // Replaced device-based date/time with System_Date (SystemDateService) - CBS Compliance Fix
        return getComputedAccountBalance(accountNo, systemDateService.getSystemDate());
    }

    /**
     * Get computed available balance for an account for a specific date
     * Formula: Balance = Previous Day Opening_Bal + SUM(Credits) - SUM(Debits) from current day transactions
     *
     * Uses 3-tier fallback logic for opening balance retrieval:
     * - Tier 1: Previous day's record (systemDate - 1)
     * - Tier 2: Last transaction date (MAX(Tran_Date) < systemDate)
     * - Tier 3: New account (return 0)
     *
     * @param accountNo The account number
     * @param systemDate The system date to use for calculations
     * @return The computed balance DTO
     */
    @Transactional(readOnly = true)
    public com.example.moneymarket.dto.AccountBalanceDTO getComputedAccountBalance(String accountNo, LocalDate systemDate) {
        // Get account balance from acct_bal for the specific date
        AcctBal currentDayBalance = acctBalRepository.findByAccountNoAndTranDate(accountNo, systemDate)
                .orElseGet(() -> acctBalRepository.findLatestByAccountNo(accountNo)
                        .orElseThrow(() -> new com.example.moneymarket.exception.ResourceNotFoundException(
                                "Account Balance", "Account Number", accountNo)));

        // Use shared 3-tier fallback logic to get previous day's opening balance
        BigDecimal previousDayOpeningBalance = accountBalanceUpdateService.getPreviousDayClosingBalance(accountNo, systemDate);

        // Get account details - try customer account first, then office account
        String accountName;
        try {
            CustAcctMaster customerAccount = custAcctMasterRepository.findById(accountNo)
                    .orElseThrow(() -> new ResourceNotFoundException("Customer Account", "Account Number", accountNo));
            accountName = customerAccount.getAcctName();
        } catch (ResourceNotFoundException e) {
            // Try office account if customer account not found
            OFAcctMaster officeAccount = ofAcctMasterRepository.findById(accountNo)
                    .orElseThrow(() -> new ResourceNotFoundException("Account", "Account Number", accountNo));
            accountName = officeAccount.getAcctName();
        }

        // Calculate debits and credits for the current system date
        BigDecimal dateDebits = tranTableRepository.sumDebitTransactionsForAccountOnDate(accountNo, systemDate)
                .orElse(BigDecimal.ZERO);

        BigDecimal dateCredits = tranTableRepository.sumCreditTransactionsForAccountOnDate(accountNo, systemDate)
                .orElse(BigDecimal.ZERO);

        // Compute balance: Previous Day Opening_Bal + Current Day Credits - Current Day Debits
        BigDecimal computedBalance = previousDayOpeningBalance
                .add(dateCredits)
                .subtract(dateDebits);

        log.debug("Computed balance for account {} on date {}: Previous Day Opening={}, Current Day Debits={}, Current Day Credits={}, Computed={}",
                accountNo, systemDate, previousDayOpeningBalance, dateDebits, dateCredits, computedBalance);

        return com.example.moneymarket.dto.AccountBalanceDTO.builder()
                .accountNo(accountNo)
                .accountName(accountName)
                .availableBalance(previousDayOpeningBalance)
                .currentBalance(currentDayBalance.getCurrentBalance())
                .todayDebits(dateDebits)
                .todayCredits(dateCredits)
                .computedBalance(computedBalance)
                .build();
    }

    /**
     * Get current GL balance
     * 
     * @param glNum The GL number
     * @return The GL balance
     */
    public BigDecimal getGLBalance(String glNum) {
        return glBalanceRepository.findLatestByGlNum(glNum)
                .map(GLBalance::getCurrentBalance)
                .orElse(BigDecimal.ZERO);
    }
}
