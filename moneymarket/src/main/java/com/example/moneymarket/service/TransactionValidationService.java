package com.example.moneymarket.service;

import com.example.moneymarket.entity.AcctBal;
import com.example.moneymarket.entity.TranTable.DrCrFlag;
import com.example.moneymarket.exception.BusinessException;
import com.example.moneymarket.repository.AcctBalRepository;
import com.example.moneymarket.repository.TranTableRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Service for transaction validation
 * 
 * Enforces the following business rules:
 * 
 * CUSTOMER ACCOUNTS (cust_flag = 'Y'):
 * - Debit transactions are allowed only up to the available balance
 * - Credit transactions have no restriction beyond standard balance updates
 * 
 * OFFICE ACCOUNTS (cust_flag = 'N'):
 * - "Debit up to available balance" rule does NOT apply
 * - Asset GL accounts: balance must never go into (+) credit
 * - Liability GL accounts: balance must never go into (-) debit
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TransactionValidationService {

    private final AcctBalRepository acctBalRepository;
    private final TranTableRepository tranTableRepository;
    private final SystemDateService systemDateService;
    private final UnifiedAccountService unifiedAccountService;
    private final GLHierarchyService glHierarchyService;
    private final AccountBalanceUpdateService accountBalanceUpdateService;

    /**
     * Validate if a transaction can be performed on an account
     * 
     * @param accountNo The account number
     * @param drCrFlag The debit/credit flag
     * @param amount The transaction amount
     * @return true if the transaction is valid, false otherwise
     * @throws BusinessException if the account does not exist or validation fails
     */
    @Transactional(readOnly = true)
    public boolean validateTransaction(String accountNo, DrCrFlag drCrFlag, BigDecimal amount) {
        // Replaced device-based date/time with System_Date (SystemDateService) - CBS Compliance Fix
        return validateTransaction(accountNo, drCrFlag, amount, systemDateService.getSystemDate());
    }

    /**
     * Validate if a transaction can be performed on an account for a specific date
     * 
     * @param accountNo The account number
     * @param drCrFlag The debit/credit flag
     * @param amount The transaction amount
     * @param systemDate The system date to use for calculations
     * @return true if the transaction is valid, false otherwise
     * @throws BusinessException if the account does not exist or validation fails
     */
    @Transactional(readOnly = true)
    public boolean validateTransaction(String accountNo, DrCrFlag drCrFlag, BigDecimal amount, LocalDate systemDate) {
        // Get unified account information
        UnifiedAccountService.AccountInfo accountInfo = unifiedAccountService.getAccountInfo(accountNo);
        
        // Get current account balance
        AcctBal balance = acctBalRepository.findLatestByAccountNo(accountNo)
                .orElseThrow(() -> new BusinessException("Balance for account " + accountNo + " not found"));
        
        // Calculate resulting balance after transaction
        BigDecimal currentBalance = balance.getCurrentBalance();
        BigDecimal resultingBalance;
        
        if (drCrFlag == DrCrFlag.D) {
            resultingBalance = currentBalance.subtract(amount);
        } else {
            resultingBalance = currentBalance.add(amount);
        }
        
        // Apply different validation rules based on account type
        if (accountInfo.isCustomerAccount()) {
            return validateCustomerAccountTransaction(accountNo, drCrFlag, amount, systemDate, accountInfo, balance);
        } else {
            return validateOfficeAccountTransaction(accountNo, drCrFlag, amount, resultingBalance, accountInfo);
        }
    }

    /**
     * Validate transaction for customer accounts
     * Business Rule: Debit transactions are allowed only up to the available balance
     * Exception: Overdraft accounts (Layer 3 GL_Num = 210201000 or 140101000) can go into negative balance
     */
    private boolean validateCustomerAccountTransaction(String accountNo, DrCrFlag drCrFlag, BigDecimal amount, 
                                                     LocalDate systemDate, UnifiedAccountService.AccountInfo accountInfo, 
                                                     AcctBal balance) {
        if (drCrFlag == DrCrFlag.D) {
            // Check if this is an overdraft account (Layer 3 GL_Num = 210201000 or 140101000)
            boolean isOverdraftAccount = glHierarchyService.isOverdraftAccount(accountInfo.getGlNum());
            
            if (isOverdraftAccount) {
                log.info("Overdraft account {} detected (GL_Num: {}). Skipping insufficient balance validation.", 
                        accountNo, accountInfo.getGlNum());
                // Allow negative balance for overdraft accounts
                return true;
            }
            
            // For non-overdraft accounts, check available balance
            BigDecimal availableBalance = calculateAvailableBalance(accountNo, balance.getCurrentBalance(), systemDate);
            
            if (amount.compareTo(availableBalance) > 0) {
                log.warn("Insufficient balance for customer account {}: available balance = {}, debit amount = {}", 
                        accountNo, availableBalance, amount);
                throw new BusinessException("Insufficient balance. Available balance: " + availableBalance + 
                                          ", Debit amount: " + amount);
            }
        }
        
        // Credit transactions have no restriction beyond standard balance updates
        return true;
    }

    /**
     * Validate transaction for office accounts
     * Business Rule: Asset GL accounts cannot go into credit, Liability GL accounts cannot go into debit
     */
    private boolean validateOfficeAccountTransaction(String accountNo, DrCrFlag drCrFlag, BigDecimal amount, 
                                                   BigDecimal resultingBalance, UnifiedAccountService.AccountInfo accountInfo) {
        // Office Asset GL accounts: balance must never go into (+) credit
        if (accountInfo.isAssetAccount() && resultingBalance.compareTo(BigDecimal.ZERO) > 0) {
            log.warn("Office Asset Account {} cannot go into credit balance. Current: {}, Resulting: {}", 
                    accountNo, resultingBalance.subtract(amount), resultingBalance);
            throw new BusinessException("Office Asset Account cannot go into credit balance. " +
                                      "Resulting balance would be: " + resultingBalance);
        }
        
        // Office Liability GL accounts: balance must never go into (-) debit
        if (accountInfo.isLiabilityAccount() && resultingBalance.compareTo(BigDecimal.ZERO) < 0) {
            log.warn("Office Liability Account {} cannot go into debit balance. Current: {}, Resulting: {}", 
                    accountNo, resultingBalance.subtract(amount), resultingBalance);
            throw new BusinessException("Office Liability Account cannot go into debit balance. " +
                                      "Resulting balance would be: " + resultingBalance);
        }
        
        return true;
    }

    /**
     * Legacy method for backward compatibility - validates debit transactions only
     * @deprecated Use validateTransaction() instead
     */
    @Deprecated
    @Transactional(readOnly = true)
    public boolean validateDebitTransaction(String accountNo, BigDecimal amount) {
        return validateTransaction(accountNo, DrCrFlag.D, amount);
    }

    /**
     * Legacy method for backward compatibility - validates debit transactions only
     * @deprecated Use validateTransaction() instead
     */
    @Deprecated
    @Transactional(readOnly = true)
    public boolean validateDebitTransaction(String accountNo, BigDecimal amount, LocalDate systemDate) {
        return validateTransaction(accountNo, DrCrFlag.D, amount, systemDate);
    }
    
    /**
     * Calculate available balance for an account
     * Available Balance = Opening_Bal - Today's debits + Today's credits
     * 
     * @param accountNo The account number
     * @param currentBalance The current balance (fallback if Opening_Bal is null)
     * @return The available balance
     */
    private BigDecimal calculateAvailableBalance(String accountNo, BigDecimal currentBalance) {
        // Replaced device-based date/time with System_Date (SystemDateService) - CBS Compliance Fix
        return calculateAvailableBalance(accountNo, currentBalance, systemDateService.getSystemDate());
    }

    /**
     * Calculate available balance for an account for a specific date
     * Available Balance = Opening_Bal - Date's debits + Date's credits
     *
     * Uses 3-tier fallback logic for opening balance retrieval:
     * - Tier 1: Previous day's record (systemDate - 1)
     * - Tier 2: Last transaction date (MAX(Tran_Date) < systemDate)
     * - Tier 3: New account (return 0)
     *
     * @param accountNo The account number
     * @param currentBalance The current balance (fallback if Opening_Bal is null)
     * @param systemDate The system date to use for calculations
     * @return The available balance
     */
    private BigDecimal calculateAvailableBalance(String accountNo, BigDecimal currentBalance, LocalDate systemDate) {
        // Use shared 3-tier fallback logic to get opening balance
        BigDecimal openingBalance = accountBalanceUpdateService.getPreviousDayClosingBalance(accountNo, systemDate);

        // Get debits for the system date (only VERIFIED transactions)
        BigDecimal dateDebits = tranTableRepository.sumDebitTransactionsForAccountOnDate(accountNo, systemDate)
                .orElse(BigDecimal.ZERO);

        // Get credits for the system date (only VERIFIED transactions)
        BigDecimal dateCredits = tranTableRepository.sumCreditTransactionsForAccountOnDate(accountNo, systemDate)
                .orElse(BigDecimal.ZERO);

        // Calculate available balance: Opening_Bal + Today's Credits - Today's Debits
        BigDecimal availableBalance = openingBalance.add(dateCredits).subtract(dateDebits);

        log.debug("Available Balance for account {} on {}: Opening={}, Credits={}, Debits={}, Available={}",
                accountNo, systemDate, openingBalance, dateCredits, dateDebits, availableBalance);

        return availableBalance;
    }
    
    /**
     * Update account balance after a transaction with validation
     * 
     * @param accountNo The account number
     * @param drCrFlag The debit/credit flag
     * @param amount The transaction amount
     * @throws BusinessException if validation fails
     */
    @Transactional
    public void updateAccountBalanceForTransaction(String accountNo, DrCrFlag drCrFlag, BigDecimal amount) {
        // Validate the transaction before updating balance
        validateTransaction(accountNo, drCrFlag, amount);
        
        // Find the account balance
        AcctBal balance = acctBalRepository.findLatestByAccountNo(accountNo)
                .orElseThrow(() -> new BusinessException("Balance for account " + accountNo + " not found"));
        
        // Calculate the balance change
        BigDecimal balanceChange = (drCrFlag == DrCrFlag.D) ? amount.negate() : amount;
        
        // Update the balance
        balance.setCurrentBalance(balance.getCurrentBalance().add(balanceChange));
        balance.setAvailableBalance(calculateAvailableBalance(accountNo, balance.getCurrentBalance()));
        // Replaced device-based date/time with System_Date (SystemDateService) - CBS Compliance Fix
        balance.setLastUpdated(systemDateService.getSystemDateTime());
        
        // Save the updated balance
        acctBalRepository.save(balance);
        
        log.info("Updated balance for account {}: {} {} {}, new balance = {}", 
                accountNo, drCrFlag, amount, balanceChange, balance.getCurrentBalance());
    }

    /**
     * Legacy method for backward compatibility
     * @deprecated Use updateAccountBalanceForTransaction() instead
     */
    @Deprecated
    @Transactional
    public void updateAccountBalance(String accountNo, BigDecimal amount) {
        // Assume positive amount is credit, negative is debit
        DrCrFlag drCrFlag = amount.compareTo(BigDecimal.ZERO) >= 0 ? DrCrFlag.C : DrCrFlag.D;
        updateAccountBalanceForTransaction(accountNo, drCrFlag, amount.abs());
    }
}
