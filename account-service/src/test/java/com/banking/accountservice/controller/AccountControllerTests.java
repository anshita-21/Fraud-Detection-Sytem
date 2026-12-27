package com.banking.accountservice.controller;

import com.banking.accountservice.TestAccounts;
import com.banking.accountservice.dto.CreateAccountRequest;
import com.banking.accountservice.service.AccountService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class AccountControllerTests {

    private static final String ACCOUNTS = "/api/v1/accounts";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private AccountService accountService;

    @Test
    void successResponsesAreUnchanged() throws Exception {
        create(json("Asha", "asha@example.com", "SAVINGS", "250.50"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accountNumber", matchesPattern("\\d{12}")))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.balance").value(250.50))
                .andExpect(jsonPath("$.dailyTransactionLimit").value(100000));

        String account = newAccount("100.00");
        String url = ACCOUNTS + "/" + account;
        mockMvc.perform(get(url)).andExpect(status().isOk())
                .andExpect(jsonPath("$.accountNumber").value(account));
        mockMvc.perform(put(url + "/deduct").param("amount", "25.50"))
                .andExpect(status().isOk()).andExpect(content().string("Balance deducted successfully"));
        mockMvc.perform(put(url + "/credit").param("amount", "0.25"))
                .andExpect(status().isOk()).andExpect(content().string("Balance credited successfully"));
        mockMvc.perform(get(url + "/balance"))
                .andExpect(status().isOk()).andExpect(content().string("74.75"));
        mockMvc.perform(put(url + "/block"))
                .andExpect(status().isOk()).andExpect(content().string("Account blocked successfully"));
    }

    @Test
    void repeatedOperationIsOkAndConflictingOneIs409() throws Exception {
        String url = ACCOUNTS + "/" + newAccount("100.00");
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(put(url + "/deduct").param("amount", "10").param("operationId", "http-1:debit"))
                    .andExpect(status().isOk());
        }
        mockMvc.perform(get(url + "/balance")).andExpect(content().string("90.00"));

        expectProblem(mockMvc.perform(put(url + "/deduct").param("amount", "11").param("operationId", "http-1:debit")),
                409, "OPERATION_CONFLICT");
    }

    @Test
    void businessErrorsHaveStatusAndCode() throws Exception {
        expectProblem(mockMvc.perform(get(ACCOUNTS + "/unknown")), 404, "ACCOUNT_NOT_FOUND")
                .andExpect(jsonPath("$.detail", containsString("unknown")));

        String url = ACCOUNTS + "/" + newAccount("200000.00");
        expectProblem(mockMvc.perform(put(url + "/deduct").param("amount", "200000.01")), 422, "INSUFFICIENT_BALANCE");
        expectProblem(mockMvc.perform(put(url + "/deduct").param("amount", "100000.01")), 422, "DAILY_LIMIT_EXCEEDED");
        mockMvc.perform(put(url + "/block"));
        expectProblem(mockMvc.perform(put(url + "/deduct").param("amount", "1")), 409, "ACCOUNT_NOT_ACTIVE");
    }

    @Test
    void duplicateEmailIs409() throws Exception {
        CreateAccountRequest existing = TestAccounts.request("10.00");
        accountService.createAccount(existing);

        expectProblem(create(json("Other", existing.getEmail(), "CURRENT", "10")), 409, "DUPLICATE_EMAIL");
    }

    @ParameterizedTest
    @CsvSource({"deduct,-5", "deduct,0", "deduct,1.001", "deduct,10000000000000", "deduct,abc", "deduct,''",
            "credit,-5", "credit,0", "credit,1.001", "credit,10000000000000", "credit,abc", "credit,''"})
    void invalidAmountIs400(String action, String amount) throws Exception {
        String url = ACCOUNTS + "/" + newAccount("100.00");

        expectProblem(mockMvc.perform(put(url + "/" + action).param("amount", amount)), 400, "VALIDATION_FAILED")
                .andExpect(jsonPath("$.errors.amount").isNotEmpty());

        mockMvc.perform(get(url + "/balance")).andExpect(content().string("100.00"));
    }

    @Test
    void tooLongOperationIdIs400() throws Exception {
        String url = ACCOUNTS + "/" + newAccount("100.00");

        expectProblem(mockMvc.perform(put(url + "/deduct").param("amount", "1").param("operationId", "x".repeat(101))),
                400, "VALIDATION_FAILED")
                .andExpect(jsonPath("$.errors.operationId").isNotEmpty());
    }

    @Test
    void invalidBodyNamesTheFields() throws Exception {
        expectProblem(create(json("", "not-an-email", "SAVINGS", "1.001")), 400, "VALIDATION_FAILED")
                .andExpect(jsonPath("$.errors.accountHolderName").value("Account holder name is required"))
                .andExpect(jsonPath("$.errors.email").value("Invalid email format"))
                .andExpect(jsonPath("$.errors.initialDeposit").isNotEmpty())
                .andExpect(jsonPath("$.detail", containsString("Invalid email format")));

        expectProblem(create(json("A", "a@example.com", "GOLD", "1")), 400, "VALIDATION_FAILED");
        expectProblem(create("{"), 400, "VALIDATION_FAILED");
    }

    @Test
    void frameworkErrorsAreProblemDetailsToo() throws Exception {
        expectProblem(mockMvc.perform(delete(ACCOUNTS + "/1")), 405, "METHOD_NOT_ALLOWED");
        expectProblem(mockMvc.perform(get("/nothing/here")), 404, "NOT_FOUND");
    }

    private ResultActions expectProblem(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").isNotEmpty());
    }

    private ResultActions create(String body) throws Exception {
        return mockMvc.perform(post(ACCOUNTS).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String json(String name, String email, String type, String deposit) {
        return """
                {"accountHolderName":"%s","email":"%s","phone":"123","accountType":"%s","initialDeposit":%s}
                """.formatted(name, email, type, deposit);
    }

    private String newAccount(String balance) {
        return accountService.createAccount(TestAccounts.request(balance)).getAccountNumber();
    }
}
