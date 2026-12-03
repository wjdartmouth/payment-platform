package com.wjdartmouth.paymentplatform.account;

import java.util.List;
import java.util.UUID;

import com.wjdartmouth.paymentplatform.api.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {
    private final JdbcTemplate jdbc;

    public AccountService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public AccountResponse getAccount(UUID accountId) {
        List<AccountResponse> accounts = jdbc.query(
                "SELECT id, currency, balance_minor FROM accounts WHERE id = ?",
                (rs, rowNum) -> new AccountResponse(
                        rs.getObject("id", UUID.class),
                        rs.getString("currency"),
                        rs.getLong("balance_minor")),
                accountId);

        if (accounts.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND",
                    "The requested account does not exist.");
        }
        return accounts.getFirst();
    }
}
