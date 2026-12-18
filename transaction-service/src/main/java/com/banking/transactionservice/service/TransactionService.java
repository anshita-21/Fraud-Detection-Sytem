package com.banking.transactionservice.service;

import com.banking.transactionservice.client.AccountServiceClient;
import com.banking.transactionservice.dto.TransactionResponse;
import com.banking.transactionservice.dto.TransferRequest;
import com.banking.transactionservice.entity.Transaction;
import com.banking.transactionservice.entity.TransactionStatus;
import com.banking.transactionservice.entity.TransactionType;
import com.banking.transactionservice.event.TransactionCompletedEvent;
import com.banking.transactionservice.event.TransactionInitiatedEvent;
import com.banking.transactionservice.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor

public class TransactionService {

    private final TransactionRepository transactionRepository;
    //get the object
    private final AccountServiceClient accountServiceClient; 
    
    //kafka template
    private final KafkaTemplate<String, Object> kafkaTemplate;
    
    private final RedisTemplate<String, String> redisTemplate;

    //Event topic defined
    private static final String TRANSACTION_INITIATED_TOPIC = "transaction.initiated";
    private static final String TRANSACTION_COMPLETED_TOPIC = "transaction.completed";
    private static final String TRANSACTION_REFUNDED_TOPIC = "transaction.refunded";
    private static final String FRAUD_DETECTED_TOPIC = "fraud.detected";

    /**
     * saga step 1: initiate transfer
     * deducts from sender via feign client
     * saves transaction as processing
     * publish event to kafka for fraud cases
     * returns
     * @param request
     * @return
     */
    public TransactionResponse transfer(TransferRequest request){
        log.info("Saga start - transfer: {} -> {} amount: {}",
                request.getSenderAccountNumber(),
                request.getReceiverAccountNumber(),
                request.getAmount());
        
        //Saga step 1: deduct from sender
        accountServiceClient.deductAccount(
                request.getSenderAccountNumber(),
                request.getAmount());

        Transaction transaction = new Transaction();
        transaction.setSenderAccountNumber(request.getSenderAccountNumber());
        transaction.setReceiverAccountNumber(request.getReceiverAccountNumber());
        transaction.setAmount(request.getAmount());
        transaction.setType(TransactionType.TRANSFER);
        transaction.setStatus(TransactionStatus.PROCESSING);
        transaction.setDescription(request.getDescription());
        transaction.setReferenceNumber(UUID.randomUUID().toString());

        Transaction savedTransaction = transactionRepository.save(transaction);
        log.info("Transaction saved as PROCESSING: {}" , savedTransaction.getId());

        //saga step 2 : Publish initiated event to kafka for fraud check
        TransactionInitiatedEvent event = new TransactionInitiatedEvent(
                //set the values
                savedTransaction.getId(),
                savedTransaction.getSenderAccountNumber(),
                savedTransaction.getReceiverAccountNumber(),
                savedTransaction.getAmount(),
                savedTransaction.getDescription()
        );

        // user initiated a transaction, and through this kafka template we will publish this
        // event to fraud detection service.
        // it will go FDS ->service ->FraudDetectionEventConsumer
        kafkaTemplate.send(TRANSACTION_INITIATED_TOPIC, savedTransaction.getId(), event);
        log.info("SAGA step 2 - transaction initiated event published : {}", savedTransaction.getId());
        
         //i need to return transactionResponse but i have transaction---> we have to convert it 
        return mapToResponse(savedTransaction);
    }
    
    //implement next endpoint from controller: getTransaction
    public TransactionResponse getTransaction(String transactionId){
        return mapToResponse(transactionRepository
                .findById(transactionId)
                .orElseThrow(() -> new RuntimeException("Transaction not found: " + transactionId)));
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

    //implement verify otp method ( will be used post notification sending the alert)
    public TransactionResponse verifyOTP(String transactionId, String otp){
        log.info(" OTP verification for for the transaction: {} ", transactionId);
        
        Transaction transaction = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new RuntimeException("Transaction not found: " + transactionId));
        
        //need to store the otp to compare it what user enters
        // we created & stored otpKey in redis under transactionEventConsumer
        String otpKey = "verification:otp" + transactionId;
        String storedOtp = redisTemplate.opsForValue().get(otpKey);
        //now compare
        if(storedOtp == null){
            log.warn("OTP expired for transaction: {} ", transactionId);
            compensateTransaction(transaction , "OTP expired - transaction cancelled and amount refunded");
            return mapToResponse(transaction);
        }
        
        if(!storedOtp.equals(otp)){
            //block account and refund
            log.warn("OTP mismatch for transaction: {}. Blocking account & refunding ", transactionId);
            redisTemplate.delete(otpKey);
            blockAccountAndCompensate(transaction, "wrong otp entered - transaction canacelled. Account blocked");
            return mapToResponse(transaction);
        }
        
        //else: otp correct - complete transaction
        log.info("OTP verified - completing transaction: {} ", transactionId);
        redisTemplate.delete(otpKey);
        completeTransaction(transaction);
        return mapToResponse(transaction);
    }

    private void compensateTransaction(Transaction transaction, String reason) {
        log.warn("SAGA COMPENSATE - refunding:{} amount : {}", transaction.getSenderAccountNumber(), transaction.getAmount());
        //credit money back to sender synchronously
        //feign client will do it -> transaction client -> accountserviceclient
        accountServiceClient.creditBalance(transaction.getSenderAccountNumber(), transaction.getAmount());

        transaction.setStatus(TransactionStatus.FLAGGED);
        transaction.setFailureReason(reason + "- saga compensation executed. amount refunded at" + LocalDateTime.now());
        transactionRepository.save(transaction);
        
        //publish  refund event -> notification service will alert user
        Map<String, Object> refundEvent = new HashMap<>();
        refundEvent.put("transactionId", transaction.getId());
        refundEvent.put("senderAccountNumber", transaction.getSenderAccountNumber());
        refundEvent.put("amount", transaction.getAmount());
        refundEvent.put("reason", reason );
        
        kafkaTemplate.send(TRANSACTION_REFUNDED_TOPIC, transaction.getId(), refundEvent);
        log.info("SAGA compensate transaction completed - {} refunded to: {}", transaction.getAmount(), transaction.getSenderAccountNumber());
    }

    private void blockAccountAndCompensate(Transaction transaction, String reason) {
        //publish fraud.detected event ---> account service will block account
        Map<String, Object> fraudEvent = new HashMap<>();
        fraudEvent.put("transactionId", transaction.getId());
        fraudEvent.put("accountNumber", transaction.getSenderAccountNumber());
        fraudEvent.put("reason", reason);

        kafkaTemplate.send(FRAUD_DETECTED_TOPIC, transaction.getSenderAccountNumber(), fraudEvent);
        log.warn("fraud.detected published - account: {} will be blocked, kindly contact to your bank", transaction.getSenderAccountNumber());
        
        //account service (accountEventConsumer) already consumes fraud.detected
        compensateTransaction(transaction, reason);
    }
    
    private void completeTransaction(Transaction transaction) {
        transaction.setStatus(TransactionStatus.COMPLETED);
        transaction.setCompletedAt(LocalDateTime.now());
        transactionRepository.save(transaction);

        //set the completed event values
        TransactionCompletedEvent completedEvent = new TransactionCompletedEvent(
                transaction.getId(),
                transaction.getSenderAccountNumber(),
                transaction.getReceiverAccountNumber() ,
                transaction.getAmount() ,
                transaction.getDescription()
        );

        kafkaTemplate.send(TRANSACTION_COMPLETED_TOPIC, transaction.getId(), completedEvent);
        log.info("completed transaction completed - transaction: {}", transaction.getId());
    }
    
    public void processCleanResult(String transactionId) {
        Transaction transaction = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new RuntimeException("Transaction not found: " + transactionId));
        
        //idempotency guard
        if(transaction.getStatus() == TransactionStatus.PROCESSING){
            log.warn("Transaction {} not processing - skipping", transactionId);
        }
        completeTransaction(transaction);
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
        response.setReferenceNumber(transaction.getReferenceNumber());
        response.setFailureReason(transaction.getFailureReason());
        response.setCreatedAt(transaction.getCreatedAt());
        response.setCompletedAt(transaction.getCompletedAt());
        
        return response;
    }
}
