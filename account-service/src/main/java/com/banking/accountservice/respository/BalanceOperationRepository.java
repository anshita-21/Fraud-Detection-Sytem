package com.banking.accountservice.respository;

import com.banking.accountservice.entity.BalanceOperation;
import com.banking.accountservice.entity.OperationType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

public interface BalanceOperationRepository extends JpaRepository<BalanceOperation, String> {

    Optional<BalanceOperation> findByOperationId(String operationId);

    @Query("""
            select coalesce(sum(o.amount), 0) from BalanceOperation o
            where o.accountNumber = :accountNumber and o.type = :type and o.createdAt >= :since""")
    BigDecimal sumAmountSince(@Param("accountNumber") String accountNumber,
                              @Param("type") OperationType type,
                              @Param("since") LocalDateTime since);
}
