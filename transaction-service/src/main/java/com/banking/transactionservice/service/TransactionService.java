package com.banking.transactionservice.service;

import com.banking.transactionservice.client.AccountServiceClient;
import com.banking.transactionservice.client.AccountServiceErrors;
import com.banking.transactionservice.dto.AccountSummary;
import com.banking.transactionservice.dto.TransactionResponse;
import com.banking.transactionservice.dto.TransferRequest;
import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.exception.ApiException;
import com.banking.transactionservice.repository.TransactionRepository;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

/**
 * The money-transfer saga. Rule of the whole class: first save what we are going to do, then call
 * account-service, then save the result. After a crash TransactionRecoveryJob finds the saved
 * intention and repeats the call; the operationId makes sure the money moves only once.
 */
@Service
@Slf4j
@RequiredArgsConstructor

public class TransactionService {

    private final TransactionRepository transactionRepository;
    private final TransactionStateService stateService;
    //get the object
    private final AccountServiceClient accountServiceClient;
    private final OtpService otpService;

    /**
     * saga step 1: initiate transfer
     * saves transaction as pending
     * deducts from sender via feign client
     * saves transaction as processing, together with the event for the fraud check
     * @return the transaction: PROCESSING, or PENDING if account-service gave no clear answer
     */
    public TransactionResponse transfer(TransferRequest request){
        log.info("Saga start - transfer: {} -> {} amount: {}",
                request.getSenderAccountNumber(),
                request.getReceiverAccountNumber(),
                request.getAmount());

        if(request.getSenderAccountNumber().equals(request.getReceiverAccountNumber())){
            throw new ApiException(HttpStatus.BAD_REQUEST, "SAME_ACCOUNT", "Sender and receiver must be different accounts.");
        }
        checkReceiver(request.getReceiverAccountNumber());

        Transaction transaction = stateService.createPending(request);
        try {
            debitSender(transaction);
            return getTransaction(transaction.getId());
        }
        catch (ApiException e) {
            throw e; //debit refused
        }
        catch (RuntimeException e) {
            //our own database failed after the debit. The saved row is still PENDING and will be
            //recovered. An error here would invite the user to transfer a second time.
            log.error("Transaction {} stays PENDING, recovery job will continue", transaction.getId(), e);
            return mapToResponse(transaction);
        }
    }

    private void checkReceiver(String accountNumber){
        AccountSummary receiver;
        try {
            receiver = accountServiceClient.getAccount(accountNumber);
        }
        catch (FeignException.NotFound e) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RECEIVER_NOT_FOUND", "Receiver account not found: " + accountNumber);
        }
        catch (RuntimeException e) {
            log.error("Could not check receiver account {}", accountNumber, e);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "ACCOUNT_SERVICE_UNAVAILABLE",
                    "The account service is not available. No money was moved, please try again later.");
        }
        if(!"ACTIVE".equals(receiver.getStatus())){
            throw new ApiException(HttpStatus.CONFLICT, "RECEIVER_NOT_ACTIVE", "Receiver account is not active: " + accountNumber);
        }
    }

    /**
     * Debits the sender of a PENDING transaction. Used by transfer and, with the same operationId,
     * by the recovery job. Three results:
     * ok      -> PROCESSING
     * refused -> FAILED, throws ApiException
     * unknown -> stays PENDING, the recovery job asks again
     */
    public void debitSender(Transaction transaction){
        String transactionId = transaction.getId();
        try {
            accountServiceClient.deductAccount(
                    transaction.getSenderAccountNumber(), transaction.getAmount(), transactionId + ":debit");
        }
        catch (FeignException e) {
            if(AccountServiceErrors.isRefusal(e)){
                ApiException refusal = AccountServiceErrors.toApiException(e, transactionId);
                if(stateService.markFailed(transactionId, refusal.getMessage())){
                    throw refusal;
                }
                return; //a parallel attempt already got a result, keep that one
            }
            log.warn("Debit result unknown for transaction {}: {}", transactionId, e.getMessage());
            return;
        }
        if(stateService.markProcessing(transactionId)){
            return;
        }
        //Somebody else changed the status. PROCESSING or later is fine, that was the same debit.
        //But if a parallel attempt was refused and saved FAILED, our debit must be given back.
        cancelAndRefund(transaction, TransactionStatus.FAILED, "Transfer cancelled after conflicting debit results", false);
    }

    //implement next endpoint from controller: getTransaction
    public TransactionResponse getTransaction(String transactionId){
        return mapToResponse(findTransaction(transactionId));
    }

    public Transaction findTransaction(String transactionId){
        return transactionRepository.findById(transactionId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TRANSACTION_NOT_FOUND",
                        "Transaction not found: " + transactionId));
    }

    //controller: getTransactionHistory endpoint
    public List<TransactionResponse> getTransactionHistory(String accountNumber){
        //query database result from transaction repository
        return  transactionRepository
                .findBySenderAccountNumberOrderByCreatedAtDesc(accountNumber)
                .stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    /**
     * implement verify otp method ( will be used post notification sending the alert)
     * There is a single attempt. Two requests at the same time both get this far, but only one of
     * them can change the status; the other one gets INVALID_STATE.
     */
    public TransactionResponse verifyOTP(String transactionId, String otp){
        Transaction transaction = findTransaction(transactionId);
        if(transaction.getStatus() != TransactionStatus.PENDING_VERIFICATION){
            throw notWaitingForOtp(transactionId);
        }

        // we created & stored the otp in redis under transactionEventConsumer
        String storedOtp = otpService.find(transactionId);
        boolean changed;
        if(storedOtp == null){
            log.warn("OTP expired for transaction: {} ", transactionId);
            changed = expireVerification(transaction);
        }
        else if(!storedOtp.equals(otp)){
            log.warn("OTP mismatch for transaction: {}. Blocking account & refunding ", transactionId);
            changed = cancelAndRefund(transaction, TransactionStatus.PENDING_VERIFICATION,
                    "Wrong OTP entered - transaction cancelled, sender account will be blocked", true);
        }
        else {
            log.info("OTP verified - completing transaction: {} ", transactionId);
            changed = stateService.markCompleted(transactionId, TransactionStatus.PENDING_VERIFICATION);
        }

        if(!changed){
            throw notWaitingForOtp(transactionId);
        }
        otpService.delete(transactionId);
        return getTransaction(transactionId);
    }

    private ApiException notWaitingForOtp(String transactionId){
        return new ApiException(HttpStatus.CONFLICT, "INVALID_STATE",
                "This transaction is not waiting for an OTP.", transactionId);
    }

    //the OTP was not entered in time: refund, but no reason to block the account
    public boolean expireVerification(Transaction transaction){
        return cancelAndRefund(transaction, TransactionStatus.PENDING_VERIFICATION,
                "OTP expired - transaction cancelled", false);
    }

    //the fraud service did not answer in time
    public boolean expireFraudCheck(Transaction transaction){
        return cancelAndRefund(transaction, TransactionStatus.PROCESSING,
                "Fraud check timed out - transaction cancelled", false);
    }

    private boolean cancelAndRefund(Transaction transaction, TransactionStatus expected, String reason, boolean blockSender){
        if(!stateService.markFlagged(transaction.getId(), expected, reason, blockSender)){
            return false;
        }
        refund(transaction);
        return true;
    }

    /**
     * SAGA COMPENSATE: credit money back to sender synchronously.
     * A failure is not passed on: refundPending stays true and the recovery job tries again.
     */
    public void refund(Transaction transaction){
        String transactionId = transaction.getId();
        try {
            accountServiceClient.creditBalance(
                    transaction.getSenderAccountNumber(), transaction.getAmount(), transactionId + ":refund");
            stateService.markRefunded(transactionId);
        }
        catch (RuntimeException e) {
            log.error("Refund of transaction {} not confirmed, will try again", transactionId, e);
        }
    }

    //fraud check found nothing: complete the transfer
    public void processCleanResult(String transactionId) {
        findTransaction(transactionId);
        //idempotency guard: a repeated or late result finds another status than PROCESSING and changes nothing
        stateService.markCompleted(transactionId, TransactionStatus.PROCESSING);
    }

    private TransactionResponse mapToResponse(Transaction transaction){
        TransactionResponse response = new TransactionResponse();
        response.setId(transaction.getId());
        response.setSenderAccountNumber(transaction.getSenderAccountNumber());
        response.setReceiverAccountNumber(transaction.getReceiverAccountNumber());
        response.setAmount(transaction.getAmount());
        response.setType(transaction.getType());
        response.setStatus(transaction.getStatus());
        response.setDescription(transaction.getDescription());
        response.setReferenceNumber(transaction.getReferenceNumber());
        response.setFailureReason(transaction.getFailureReason());
        response.setCreatedAt(transaction.getCreatedAt());
        response.setCompletedAt(transaction.getCompletedAt());
        response.setRefundPending(transaction.getRefundPending());
        response.setRefundedAt(transaction.getRefundedAt());

        return response;
    }
}
