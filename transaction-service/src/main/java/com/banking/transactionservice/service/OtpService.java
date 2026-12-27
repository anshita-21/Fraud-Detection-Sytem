package com.banking.transactionservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;

//Keeps OTPs in redis only, where they disappear by themselves after 5 minutes
@Service
@Slf4j
@RequiredArgsConstructor
public class OtpService {

    public static final Duration OTP_VALIDITY = Duration.ofMinutes(5);
    private static final String KEY_PREFIX = "verification:otp";

    private final RedisTemplate<String, String> redisTemplate;
    private final SecureRandom secureRandom = new SecureRandom(); //Math.random() can be predicted

    //returns the OTP of this transaction. If the event is delivered twice, both get the same OTP.
    public String getOrCreate(String transactionId) {
        String newOtp = String.format("%06d", secureRandom.nextInt(1_000_000));
        redisTemplate.opsForValue().setIfAbsent(KEY_PREFIX + transactionId, newOtp, OTP_VALIDITY);
        String otp = find(transactionId);
        if (otp == null) {
            throw new IllegalStateException("OTP could not be stored for transaction " + transactionId);
        }
        return otp;
    }

    //null = expired or never created
    public String find(String transactionId) {
        return redisTemplate.opsForValue().get(KEY_PREFIX + transactionId);
    }

    //only tidying up: the transaction status already prevents a second use, so a failure is harmless
    public void delete(String transactionId) {
        try {
            redisTemplate.delete(KEY_PREFIX + transactionId);
        }
        catch (RuntimeException e) {
            log.warn("Could not delete OTP of transaction {}, it will expire by itself", transactionId);
        }
    }
}
